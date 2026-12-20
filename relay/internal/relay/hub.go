package relay

import (
	"crypto/subtle"
	"encoding/json"
	"errors"
	"sync"
	"time"

	"blowunlock/relay/internal/store"
	"github.com/gorilla/websocket"
)

const (
	RelayProtocolVersion   = "1.0.0"
	CloseCodeBadVersion    = 4001
	CloseCodeTimeout       = 4002
	CloseCodePeerUnavail   = 4003
	MaxFrameBytes          = 128 * 1024
	MaxPendingFrames       = 16
	MaxPendingBytes        = 128 * 1024
	JoinReadTimeout        = 10 * time.Second
)

type joinMessage struct {
	SID     string `json:"sid"`
	Token   string `json:"token"`
	Role    string `json:"role"`
	Version string `json:"version"`
}

type peerConn struct {
	conn *websocket.Conn
	mu   sync.Mutex
}

func (p *peerConn) writeBinary(data []byte) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	_ = p.conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
	return p.conn.WriteMessage(websocket.BinaryMessage, data)
}

func (p *peerConn) closeWithCode(code int, reason string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	_ = p.conn.SetWriteDeadline(time.Now().Add(2 * time.Second))
	_ = p.conn.WriteControl(
		websocket.CloseMessage,
		websocket.FormatCloseMessage(code, reason),
		time.Now().Add(2*time.Second),
	)
	_ = p.conn.Close()
}

type Session struct {
	ID             string
	PCJoinToken    string
	PhoneJoinToken string
	ExpiresAt      time.Time

	mu           sync.Mutex
	pcJoined     bool
	phoneJoined  bool
	pc           *peerConn
	phone        *peerConn
	pendingForPC [][]byte
	pendingForPh [][]byte
	pendingBytes int
	closed       bool
	timer        *time.Timer
	joinTimer    *time.Timer
}

type SessionHub struct {
	mu       sync.Mutex
	sessions map[string]*Session
}

func NewSessionHub() *SessionHub {
	return &SessionHub{
		sessions: make(map[string]*Session),
	}
}

func (h *SessionHub) Create(ttl time.Duration) (*Session, error) {
	return h.CreateWithPhoneJoinTimeout(ttl, 0)
}

func (h *SessionHub) CreateWithPhoneJoinTimeout(ttl, phoneJoinTimeout time.Duration) (*Session, error) {
	sid, err := store.RandomHex(24)
	if err != nil {
		return nil, err
	}
	pcTok, err := store.RandomHex(24)
	if err != nil {
		return nil, err
	}
	phoneTok, err := store.RandomHex(24)
	if err != nil {
		return nil, err
	}

	s := &Session{
		ID:             sid,
		PCJoinToken:    pcTok,
		PhoneJoinToken: phoneTok,
		ExpiresAt:      time.Now().Add(ttl),
	}

	h.mu.Lock()
	h.sessions[sid] = s
	h.mu.Unlock()

	s.mu.Lock()
	s.timer = time.AfterFunc(ttl, func() {
		h.expire(sid, CloseCodeTimeout, "session expired")
	})
	if phoneJoinTimeout > 0 && phoneJoinTimeout < ttl {
		s.joinTimer = time.AfterFunc(phoneJoinTimeout, func() {
			s.mu.Lock()
			joined := s.phoneJoined
			s.mu.Unlock()
			if !joined {
				h.expire(sid, CloseCodePeerUnavail, "phone did not join in time")
			}
		})
	}
	s.mu.Unlock()

	return s, nil
}

func (h *SessionHub) expire(sid string, code int, reason string) {
	h.mu.Lock()
	s, ok := h.sessions[sid]
	if ok {
		delete(h.sessions, sid)
	}
	h.mu.Unlock()
	if !ok {
		return
	}

	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return
	}
	s.closed = true
	if s.timer != nil {
		s.timer.Stop()
	}
	if s.joinTimer != nil {
		s.joinTimer.Stop()
	}
	pc := s.pc
	phone := s.phone
	s.mu.Unlock()

	if pc != nil {
		pc.closeWithCode(code, reason)
	}
	if phone != nil {
		phone.closeWithCode(code, reason)
	}
}

func (h *SessionHub) HandleConn(conn *websocket.Conn) {
	conn.SetReadLimit(MaxFrameBytes)
	_ = conn.SetReadDeadline(time.Now().Add(JoinReadTimeout))

	msgType, raw, err := conn.ReadMessage()
	if err != nil || msgType != websocket.TextMessage {
		_ = conn.Close()
		return
	}
	_ = conn.SetReadDeadline(time.Time{})

	var join joinMessage
	if err := json.Unmarshal(raw, &join); err != nil {
		_ = conn.Close()
		return
	}

	p := &peerConn{conn: conn}
	if join.Version != RelayProtocolVersion {
		p.closeWithCode(CloseCodeBadVersion, "unsupported relay version")
		return
	}
	if join.Role != "pc" && join.Role != "phone" {
		p.closeWithCode(websocket.ClosePolicyViolation, "invalid role")
		return
	}

	h.mu.Lock()
	s, ok := h.sessions[join.SID]
	h.mu.Unlock()
	if !ok {
		p.closeWithCode(CloseCodeTimeout, "unknown session")
		return
	}

	var toFlush [][]byte
	s.mu.Lock()
	if s.closed || time.Now().After(s.ExpiresAt) {
		s.mu.Unlock()
		p.closeWithCode(CloseCodeTimeout, "session expired")
		return
	}

	if join.Role == "pc" {
		if s.pcJoined || subtle.ConstantTimeCompare([]byte(join.Token), []byte(s.PCJoinToken)) != 1 {
			s.mu.Unlock()
			p.closeWithCode(websocket.ClosePolicyViolation, "unauthorized")
			return
		}
		s.pcJoined = true
		s.pc = p
		toFlush = s.pendingForPC
		s.pendingForPC = nil
	} else {
		if s.phoneJoined || subtle.ConstantTimeCompare([]byte(join.Token), []byte(s.PhoneJoinToken)) != 1 {
			s.mu.Unlock()
			p.closeWithCode(websocket.ClosePolicyViolation, "unauthorized")
			return
		}
		s.phoneJoined = true
		s.phone = p
		if s.joinTimer != nil {
			s.joinTimer.Stop()
		}
		toFlush = s.pendingForPh
		s.pendingForPh = nil
	}
	s.mu.Unlock()

	for _, frame := range toFlush {
		if err := p.writeBinary(frame); err != nil {
			h.closePeerGone(s, join.Role)
			return
		}
	}

	h.pump(s, p, join.Role)
}

func (h *SessionHub) pump(s *Session, self *peerConn, role string) {
	defer h.closePeerGone(s, role)

	for {
		_ = self.conn.SetReadDeadline(s.ExpiresAt)
		msgType, data, err := self.conn.ReadMessage()
		if err != nil {
			return
		}
		if msgType != websocket.BinaryMessage {
			continue
		}

		peer, err := s.enqueueOrGetPeer(role, data)
		if err != nil {
			return
		}
		if peer != nil {
			if err := peer.writeBinary(data); err != nil {
				return
			}
		}
	}
}

func (s *Session) enqueueOrGetPeer(fromRole string, data []byte) (*peerConn, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return nil, errors.New("session closed")
	}

	if fromRole == "pc" {
		if s.phone != nil {
			return s.phone, nil
		}
		if len(s.pendingForPh) >= MaxPendingFrames || s.pendingBytes+len(data) > MaxPendingBytes {
			return nil, errors.New("pending buffer overflow")
		}
		cp := append([]byte(nil), data...)
		s.pendingForPh = append(s.pendingForPh, cp)
		s.pendingBytes += len(cp)
		return nil, nil
	}

	if s.pc != nil {
		return s.pc, nil
	}
	if len(s.pendingForPC) >= MaxPendingFrames || s.pendingBytes+len(data) > MaxPendingBytes {
		return nil, errors.New("pending buffer overflow")
	}
	cp := append([]byte(nil), data...)
	s.pendingForPC = append(s.pendingForPC, cp)
	s.pendingBytes += len(cp)
	return nil, nil
}

func (h *SessionHub) closePeerGone(s *Session, goneRole string) {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return
	}
	s.closed = true
	if s.timer != nil {
		s.timer.Stop()
	}
	var other *peerConn
	if goneRole == "pc" {
		other = s.phone
	} else {
		other = s.pc
	}
	s.mu.Unlock()

	h.mu.Lock()
	delete(h.sessions, s.ID)
	h.mu.Unlock()

	if other != nil {
		other.closeWithCode(CloseCodePeerUnavail, "peer disconnected")
	}
}
