package relay

import (
	"crypto/sha3"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"regexp"
	"strings"
	"sync"
	"time"

	"blowunlock/relay/internal/store"
	"github.com/gorilla/websocket"
)

const (
	DefaultWSDirectAckTimeout = 500 * time.Millisecond
	MaxPhoneWSReadBytes       = 64 * 1024
	MaxDirectSessionsPerPhone = 16
)

var hex64Re = regexp.MustCompile(`^[0-9A-F]{64}$`)

type WakePayload struct {
	Type      string `json:"type"`
	SessionID string `json:"sessionId"`
	RelayURL  string `json:"relayUrl"`
	JoinToken string `json:"joinToken"`
	Direct    bool   `json:"direct,omitempty"`
}

type phoneWSInbound struct {
	Type      string `json:"type"`
	SessionID string `json:"sessionId"`
	JoinToken string `json:"joinToken"`
	DataB64   string `json:"dataB64"`
}

type phoneWSRelayFrame struct {
	Type      string `json:"type"`
	SessionID string `json:"sessionId"`
	DataB64   string `json:"dataB64"`
}

type phoneWSRelayClose struct {
	Type      string `json:"type"`
	SessionID string `json:"sessionId"`
	Code      int    `json:"code"`
	Reason    string `json:"reason,omitempty"`
}

type WakeDispatcher interface {
	Wake(phoneID string, payload WakePayload) error
}

type AsyncUnlockWaker interface {
	WakeAsync(phoneID string, payload WakePayload, onFail func(code int, reason string)) error
}

var ErrPhoneOffline = errors.New("phone not connected")

type WSWakeHub struct {
	mu           sync.RWMutex
	phones       map[string]*phoneWakeConn
	pingInterval time.Duration
	sessions     *SessionHub
	ackTimeout   time.Duration
}

type pendingAck struct {
	token string
	ch    chan struct{}
}

type phoneWakeConn struct {
	conn        *websocket.Conn
	directRelay bool
	writeMu     sync.Mutex
	done        chan struct{}
	closeOnce   sync.Once

	stateMu     sync.Mutex
	pendingAcks map[string]pendingAck
	sessions    map[string]*Session
}

func (p *phoneWakeConn) signalDone() {
	p.closeOnce.Do(func() {
		close(p.done)
	})
}

func (p *phoneWakeConn) writeText(data []byte) error {
	p.writeMu.Lock()
	defer p.writeMu.Unlock()
	_ = p.conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	return p.conn.WriteMessage(websocket.TextMessage, data)
}

func (p *phoneWakeConn) claimAckTimeout(sid string) bool {
	p.stateMu.Lock()
	_, stillPending := p.pendingAcks[sid]
	if stillPending {
		delete(p.pendingAcks, sid)
	}
	p.stateMu.Unlock()
	return stillPending
}

type directPhonePeer struct {
	conn      *phoneWakeConn
	sessionID string
	closed    bool // protected by conn.stateMu
}

func (d *directPhonePeer) writeBinary(data []byte) error {
	msg, err := json.Marshal(phoneWSRelayFrame{
		Type:      "relay_frame",
		SessionID: d.sessionID,
		DataB64:   base64.StdEncoding.EncodeToString(data),
	})
	if err != nil {
		return err
	}
	return d.conn.writeText(msg)
}

func (d *directPhonePeer) closeWithCode(code int, reason string) {
	d.conn.stateMu.Lock()
	d.closed = true
	delete(d.conn.sessions, d.sessionID)
	d.conn.stateMu.Unlock()

	msg, err := json.Marshal(phoneWSRelayClose{
		Type:      "relay_close",
		SessionID: d.sessionID,
		Code:      code,
		Reason:    reason,
	})
	if err == nil {
		_ = d.conn.writeText(msg)
	}
}

func NewWSWakeHub(pingInterval time.Duration) *WSWakeHub {
	if pingInterval <= 0 {
		pingInterval = 60 * time.Second
	}
	return &WSWakeHub{
		phones:       make(map[string]*phoneWakeConn),
		pingInterval: pingInterval,
		ackTimeout:   DefaultWSDirectAckTimeout,
	}
}

func (w *WSWakeHub) SetSessionHub(sessions *SessionHub) {
	w.sessions = sessions
}

func (w *WSWakeHub) SetAckTimeout(d time.Duration) {
	if d > 0 {
		w.ackTimeout = d
	}
}

func (w *WSWakeHub) ServePhone(phoneID string, conn *websocket.Conn) {
	w.ServePhoneWithOptions(phoneID, conn, false)
}

func (w *WSWakeHub) ServePhoneWithOptions(phoneID string, conn *websocket.Conn, directRelay bool) {
	if directRelay {
		conn.SetReadLimit(MaxPhoneWSReadBytes)
	} else {
		conn.SetReadLimit(4096)
	}
	p := &phoneWakeConn{
		conn:        conn,
		directRelay: directRelay,
		done:        make(chan struct{}),
		pendingAcks: make(map[string]pendingAck),
		sessions:    make(map[string]*Session),
	}

	w.mu.Lock()
	if old, ok := w.phones[phoneID]; ok {
		old.signalDone()
		_ = old.conn.Close()
	}
	w.phones[phoneID] = p
	w.mu.Unlock()

	defer func() {
		p.signalDone()
		w.mu.Lock()
		if cur, ok := w.phones[phoneID]; ok && cur == p {
			delete(w.phones, phoneID)
		}
		w.mu.Unlock()

		// Clean up all multiplexed sessions attached to this connection.
		p.stateMu.Lock()
		active := make([]*Session, 0, len(p.sessions))
		for sid, sess := range p.sessions {
			active = append(active, sess)
			delete(p.sessions, sid)
		}
		for sid := range p.pendingAcks {
			delete(p.pendingAcks, sid)
		}
		p.stateMu.Unlock()

		if w.sessions != nil {
			for _, sess := range active {
				w.sessions.CloseFromDirectPhone(sess)
			}
		}
		_ = conn.Close()
	}()

	_ = conn.SetReadDeadline(time.Now().Add(w.pingInterval*2 + 15*time.Second))
	conn.SetPongHandler(func(string) error {
		return conn.SetReadDeadline(time.Now().Add(w.pingInterval*2 + 15*time.Second))
	})

	go func() {
		ticker := time.NewTicker(w.pingInterval)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				p.writeMu.Lock()
				_ = p.conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
				err := p.conn.WriteMessage(websocket.PingMessage, nil)
				p.writeMu.Unlock()
				if err != nil {
					_ = conn.Close()
					return
				}
			case <-p.done:
				return
			}
		}
	}()

	for {
		msgType, raw, err := conn.ReadMessage()
		if err != nil {
			return
		}
		if msgType != websocket.TextMessage {
			continue
		}
		trimmed := strings.TrimSpace(string(raw))
		if trimmed == "ping" {
			if err := p.writeText([]byte("pong")); err != nil {
				return
			}
			_ = conn.SetReadDeadline(time.Now().Add(w.pingInterval*2 + 15*time.Second))
			continue
		}
		if !directRelay || w.sessions == nil || len(trimmed) == 0 || trimmed[0] != '{' {
			continue
		}
		_ = conn.SetReadDeadline(time.Now().Add(w.pingInterval*2 + 15*time.Second))
		w.handlePhoneControlMessage(p, []byte(trimmed))
	}
}

func (w *WSWakeHub) handlePhoneControlMessage(p *phoneWakeConn, raw []byte) {
	var msg phoneWSInbound
	if err := json.Unmarshal(raw, &msg); err != nil {
		return
	}

	switch msg.Type {
	case "unlock_ack":
		if msg.SessionID == "" || msg.JoinToken == "" {
			return
		}
		// Atomically claim the pending ACK only if the joinToken matches in constant time.
		p.stateMu.Lock()
		pa, ok := p.pendingAcks[msg.SessionID]
		matched := ok && subtle.ConstantTimeCompare([]byte(msg.JoinToken), []byte(pa.token)) == 1
		if matched {
			delete(p.pendingAcks, msg.SessionID)
		}
		p.stateMu.Unlock()
		if !matched {
			return
		}
		close(pa.ch)

		peer := &directPhonePeer{conn: p, sessionID: msg.SessionID}
		sess, err := w.sessions.AttachDirectPhone(msg.SessionID, msg.JoinToken, peer)
		if err != nil {
			return
		}
		p.stateMu.Lock()
		if !peer.closed {
			p.sessions[msg.SessionID] = sess
		}
		p.stateMu.Unlock()

	case "relay_frame":
		if msg.SessionID == "" || msg.DataB64 == "" {
			return
		}
		p.stateMu.Lock()
		sess, ok := p.sessions[msg.SessionID]
		p.stateMu.Unlock()
		if !ok {
			return
		}
		data, err := base64.StdEncoding.DecodeString(msg.DataB64)
		if err != nil || len(data) == 0 || len(data) > MaxFrameBytes {
			return
		}
		if err := w.sessions.ForwardFromDirectPhone(sess, data); err != nil {
			p.stateMu.Lock()
			delete(p.sessions, msg.SessionID)
			p.stateMu.Unlock()
		}

	case "relay_close":
		if msg.SessionID == "" {
			return
		}
		p.stateMu.Lock()
		sess, ok := p.sessions[msg.SessionID]
		delete(p.sessions, msg.SessionID)
		p.stateMu.Unlock()
		if ok {
			w.sessions.CloseFromDirectPhone(sess)
		}
	}
}

func (w *WSWakeHub) GetConn(phoneID string) (*phoneWakeConn, bool) {
	w.mu.RLock()
	p, ok := w.phones[phoneID]
	w.mu.RUnlock()
	return p, ok
}

func (w *WSWakeHub) evictConn(phoneID string, target *phoneWakeConn) {
	target.signalDone()
	w.mu.Lock()
	if cur, ok := w.phones[phoneID]; ok && cur == target {
		delete(w.phones, phoneID)
	}
	w.mu.Unlock()
	_ = target.conn.Close()
}

func (w *WSWakeHub) WakeDirect(p *phoneWakeConn, payload WakePayload) (<-chan struct{}, error) {
	directPayload := payload
	directPayload.Direct = true
	data, err := json.Marshal(directPayload)
	if err != nil {
		return nil, err
	}

	ackCh := make(chan struct{})
	p.stateMu.Lock()
	if len(p.pendingAcks)+len(p.sessions) >= MaxDirectSessionsPerPhone {
		p.stateMu.Unlock()
		return nil, errors.New("too many concurrent direct sessions")
	}
	p.pendingAcks[payload.SessionID] = pendingAck{token: payload.JoinToken, ch: ackCh}
	p.stateMu.Unlock()

	if err := p.writeText(data); err != nil {
		p.claimAckTimeout(payload.SessionID)
		p.signalDone()
		_ = p.conn.Close()
		return nil, ErrPhoneOffline
	}
	return ackCh, nil
}

func (w *WSWakeHub) Wake(phoneID string, payload WakePayload) error {
	w.mu.RLock()
	p, ok := w.phones[phoneID]
	w.mu.RUnlock()
	if !ok {
		return ErrPhoneOffline
	}
	data, err := json.Marshal(payload)
	if err != nil {
		return err
	}
	if err := p.writeText(data); err != nil {
		p.signalDone()
		_ = p.conn.Close()
		return ErrPhoneOffline
	}
	return nil
}

func (w *WSWakeHub) WakeAsync(phoneID string, payload WakePayload, onFail func(code int, reason string)) error {
	conn, ok := w.GetConn(phoneID)
	if !ok {
		return ErrPhoneOffline
	}
	if !conn.directRelay {
		return w.Wake(phoneID, payload)
	}
	ackCh, err := w.WakeDirect(conn, payload)
	if err != nil {
		return err
	}
	timeout := w.ackTimeout
	if timeout <= 0 {
		timeout = DefaultWSDirectAckTimeout
	}
	go func() {
		timer := time.NewTimer(timeout)
		defer timer.Stop()
		select {
		case <-ackCh:
			return
		case <-conn.done:
			select {
			case <-ackCh:
				return
			default:
			}
			conn.claimAckTimeout(payload.SessionID)
		case <-timer.C:
			if !conn.claimAckTimeout(payload.SessionID) {
				return
			}
			w.evictConn(phoneID, conn)
		}
		if onFail != nil {
			onFail(CloseCodePeerUnavail, "phone ws ack timeout")
		}
	}()
	return nil
}

func (w *WSWakeHub) IsOnline(phoneID string) bool {
	w.mu.RLock()
	_, ok := w.phones[phoneID]
	w.mu.RUnlock()
	return ok
}

type pairClaim struct {
	SessionID   string
	PCJoinToken string
	ExpiresAt   time.Time
}

type Config struct {
	AdminSecret        string
	PublicWSURL        string
	TrustProxy         bool
	UnlockTTL          time.Duration
	PhoneJoinTimeout   time.Duration
	WSDirectAckTimeout time.Duration
	PairingTTL         time.Duration
	PingInterval       time.Duration
	RatePerMinute      float64
	RateBurst          float64
}

type Server struct {
	cfg        Config
	tokens     *store.TokenStore
	fcmStore   *store.FCMStore
	fcmEnabled bool
	sessions   *SessionHub
	wakeHub    *WSWakeHub
	waker      WakeDispatcher
	limiter    *RateLimiter

	claimsMu sync.Mutex
	claims   map[string]pairClaim

	upgrader websocket.Upgrader
}

func NewServer(cfg Config, tokens *store.TokenStore) *Server {
	if cfg.UnlockTTL <= 0 {
		cfg.UnlockTTL = 60 * time.Second
	}
	if cfg.PhoneJoinTimeout <= 0 {
		cfg.PhoneJoinTimeout = 5 * time.Second
	}
	if cfg.WSDirectAckTimeout <= 0 {
		cfg.WSDirectAckTimeout = DefaultWSDirectAckTimeout
	}
	if cfg.PairingTTL <= 0 {
		cfg.PairingTTL = 120 * time.Second
	}
	if cfg.RatePerMinute <= 0 {
		cfg.RatePerMinute = 30
	}
	if cfg.RateBurst <= 0 {
		cfg.RateBurst = 10
	}
	sessions := NewSessionHub()
	wakeHub := NewWSWakeHub(cfg.PingInterval)
	wakeHub.SetSessionHub(sessions)
	wakeHub.SetAckTimeout(cfg.WSDirectAckTimeout)
	return &Server{
		cfg:      cfg,
		tokens:   tokens,
		sessions: sessions,
		wakeHub:  wakeHub,
		waker:    wakeHub,
		limiter:  NewRateLimiter(cfg.RatePerMinute, cfg.RateBurst),
		claims:   make(map[string]pairClaim),
		upgrader: websocket.Upgrader{
			ReadBufferSize:  4096,
			WriteBufferSize: 4096,
			// Native clients do not send Origin; block cross-site browser upgrades.
			CheckOrigin: func(r *http.Request) bool {
				return r.Header.Get("Origin") == ""
			},
		},
	}
}

func (s *Server) SetWakeDispatcher(w WakeDispatcher) {
	s.waker = w
}

func (s *Server) SetFCM(fcmStore *store.FCMStore, fcm WakeDispatcher) {
	s.fcmStore = fcmStore
	if fcm != nil {
		s.fcmEnabled = true
		hybrid := NewHybridWakeDispatcher(s.wakeHub, fcm)
		hybrid.SetAckTimeout(s.cfg.WSDirectAckTimeout)
		s.waker = hybrid
	}
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", s.handleHealth)
	mux.HandleFunc("POST /rest/pcbu/pollCloudPairing", s.handlePollCloudPairing)
	mux.HandleFunc("POST /rest/pcbu/cloudUnlock", s.handleCloudUnlock)
	mux.HandleFunc("GET /relay", s.handleRelayWS)
	mux.HandleFunc("GET /api/phone/ws", s.handlePhoneWakeWS)
	mux.HandleFunc("GET /api/phone/ping", s.handlePhonePing)
	mux.HandleFunc("POST /api/phone/pair/claim", s.handleClaimPairing)
	mux.HandleFunc("POST /api/phone/tokens/revoke", s.handleRevokeToken)
	mux.HandleFunc("POST /api/phone/fcm/register", s.handleRegisterFCM)
	mux.HandleFunc("POST /api/phone/fcm/unregister", s.handleUnregisterFCM)
	return mux
}

func (s *Server) handleHealth(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
}

func (s *Server) handlePhonePing(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "ping") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	if !s.checkAdminAuth(r) {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "UNAUTHORIZED"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
}

func (s *Server) checkAdminAuth(r *http.Request) bool {
	if s.cfg.AdminSecret == "" {
		return false
	}
	auth := r.Header.Get("Authorization")
	const prefix = "Bearer "
	if !strings.HasPrefix(auth, prefix) {
		return false
	}
	provided := auth[len(prefix):]
	return subtle.ConstantTimeCompare([]byte(provided), []byte(s.cfg.AdminSecret)) == 1
}

func (s *Server) allowRequest(r *http.Request, scope string) bool {
	ip := ClientIP(r, s.cfg.TrustProxy)
	return s.limiter.Allow(scope + ":" + ip)
}

func (s *Server) relayURLFor(r *http.Request) string {
	if s.cfg.PublicWSURL != "" {
		return s.cfg.PublicWSURL
	}
	scheme := "ws"
	if r.TLS != nil || strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https") {
		scheme = "wss"
	}
	return scheme + "://" + r.Host + "/relay"
}

func (s *Server) handleClaimPairing(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "claim") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	if !s.checkAdminAuth(r) {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "UNAUTHORIZED"})
		return
	}

	var req struct {
		ServerID string `json:"serverId"`
		PhoneID  string `json:"phoneId"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}
	serverID := strings.ToUpper(strings.TrimSpace(req.ServerID))
	phoneID := strings.TrimSpace(req.PhoneID)
	if !hex64Re.MatchString(serverID) || phoneID == "" || len(phoneID) > 128 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_REQUEST"})
		return
	}

	sess, err := s.sessions.Create(s.cfg.PairingTTL)
	if err != nil {
		log.Printf("create pairing session failed: %v", err)
		writeJSON(w, http.StatusInternalServerError, map[string]string{"result": "ERROR"})
		return
	}
	cloudToken, err := s.tokens.Issue(phoneID)
	if err != nil {
		log.Printf("issue cloud token failed: %v", err)
		writeJSON(w, http.StatusInternalServerError, map[string]string{"result": "ERROR"})
		return
	}

	now := time.Now()
	s.claimsMu.Lock()
	for k, c := range s.claims {
		if now.After(c.ExpiresAt) {
			delete(s.claims, k)
		}
	}
	s.claims[serverID] = pairClaim{
		SessionID:   sess.ID,
		PCJoinToken: sess.PCJoinToken,
		ExpiresAt:   sess.ExpiresAt,
	}
	s.claimsMu.Unlock()

	writeJSON(w, http.StatusOK, map[string]string{
		"result":     "OK",
		"sessionId":  sess.ID,
		"relayUrl":   s.relayURLFor(r),
		"joinToken":  sess.PhoneJoinToken,
		"cloudToken": cloudToken,
	})
}

func (s *Server) handlePollCloudPairing(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "poll") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}

	var req struct {
		PollSecret string `json:"pollSecret"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}
	if len(req.PollSecret) < 16 || len(req.PollSecret) > 256 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_SECRET"})
		return
	}

	sum := sha3.Sum256([]byte(req.PollSecret))
	serverID := strings.ToUpper(hex.EncodeToString(sum[:]))

	s.claimsMu.Lock()
	claim, ok := s.claims[serverID]
	if ok {
		delete(s.claims, serverID)
	}
	s.claimsMu.Unlock()

	if !ok || time.Now().After(claim.ExpiresAt) {
		w.WriteHeader(http.StatusNoContent)
		return
	}

	writeJSON(w, http.StatusOK, map[string]string{
		"result":    "OK",
		"sessionId": claim.SessionID,
		"relayUrl":  s.relayURLFor(r),
		"joinToken": claim.PCJoinToken,
	})
}

func (s *Server) handleCloudUnlock(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "unlock") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}

	var req struct {
		Token string `json:"token"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}

	phoneID, err := s.tokens.Lookup(req.Token)
	if errors.Is(err, store.ErrRevokedToken) {
		writeJSON(w, http.StatusGone, map[string]string{"result": "PAIRING_REVOKED"})
		return
	}
	if err != nil {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "INVALID_TOKEN"})
		return
	}

	sess, err := s.sessions.CreateWithPhoneJoinTimeout(s.cfg.UnlockTTL, s.cfg.PhoneJoinTimeout)
	if err != nil {
		log.Printf("create unlock session failed: %v", err)
		writeJSON(w, http.StatusInternalServerError, map[string]string{"result": "ERROR"})
		return
	}

	relayURL := s.relayURLFor(r)
	payload := WakePayload{
		Type:      "unlock_wake",
		SessionID: sess.ID,
		RelayURL:  relayURL,
		JoinToken: sess.PhoneJoinToken,
	}

	if asyncWaker, ok := s.waker.(AsyncUnlockWaker); ok {
		err = asyncWaker.WakeAsync(phoneID, payload, func(code int, reason string) {
			s.sessions.expire(sess.ID, code, reason)
		})
	} else {
		err = s.waker.Wake(phoneID, payload)
	}
	if err != nil {
		s.sessions.expire(sess.ID, CloseCodePeerUnavail, "phone unreachable")
		writeJSON(w, http.StatusFailedDependency, map[string]string{"result": "PHONE_UNREACHABLE"})
		return
	}

	writeJSON(w, http.StatusOK, map[string]string{
		"result":    "OK",
		"sessionId": sess.ID,
		"relayUrl":  relayURL,
		"joinToken": sess.PCJoinToken,
	})
}

func (s *Server) handleRevokeToken(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "revoke") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	if !s.checkAdminAuth(r) {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "UNAUTHORIZED"})
		return
	}

	var req struct {
		Token string `json:"token"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}
	if err := s.tokens.Revoke(req.Token); err != nil {
		writeJSON(w, http.StatusNotFound, map[string]string{"result": "NOT_FOUND"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"result": "OK"})
}

func (s *Server) handleRegisterFCM(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "fcm") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	if !s.checkAdminAuth(r) {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "UNAUTHORIZED"})
		return
	}
	if s.fcmStore == nil || !s.fcmEnabled {
		writeJSON(w, http.StatusNotImplemented, map[string]string{"result": "FCM_NOT_CONFIGURED"})
		return
	}

	var req struct {
		PhoneID  string `json:"phoneId"`
		FCMToken string `json:"fcmToken"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}
	phoneID := strings.TrimSpace(req.PhoneID)
	fcmToken := strings.TrimSpace(req.FCMToken)
	if phoneID == "" || len(phoneID) > 128 || fcmToken == "" || len(fcmToken) > 4096 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_REQUEST"})
		return
	}
	if err := s.fcmStore.Register(phoneID, fcmToken); err != nil {
		log.Printf("save fcm token failed: %v", err)
		writeJSON(w, http.StatusInternalServerError, map[string]string{"result": "ERROR"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"result": "OK", "fcmConfigured": true})
}

func (s *Server) handleUnregisterFCM(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "fcm") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	if !s.checkAdminAuth(r) {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "UNAUTHORIZED"})
		return
	}
	if s.fcmStore == nil {
		writeJSON(w, http.StatusOK, map[string]string{"result": "OK"})
		return
	}

	var req struct {
		PhoneID string `json:"phoneId"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}
	phoneID := strings.TrimSpace(req.PhoneID)
	if phoneID == "" || len(phoneID) > 128 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_REQUEST"})
		return
	}
	if err := s.fcmStore.Unregister(phoneID); err != nil {
		log.Printf("unregister fcm token failed: %v", err)
		writeJSON(w, http.StatusInternalServerError, map[string]string{"result": "ERROR"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"result": "OK"})
}

func (s *Server) handlePhoneWakeWS(w http.ResponseWriter, r *http.Request) {
	if !s.checkAdminAuth(r) {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "UNAUTHORIZED"})
		return
	}
	phoneID := strings.TrimSpace(r.URL.Query().Get("phoneId"))
	if phoneID == "" || len(phoneID) > 128 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_PHONE_ID"})
		return
	}
	directRelay := r.URL.Query().Get("direct") == "1"
	var respHeader http.Header
	if directRelay {
		respHeader = http.Header{"X-Direct-Relay": []string{"1"}}
	}
	conn, err := s.upgrader.Upgrade(w, r, respHeader)
	if err != nil {
		return
	}
	s.wakeHub.ServePhoneWithOptions(phoneID, conn, directRelay)
}

func (s *Server) handleRelayWS(w http.ResponseWriter, r *http.Request) {
	// Optional single-RTT header-based join (headers only — never query params so proxy access logs never record tokens).
	sid := strings.TrimSpace(r.Header.Get("X-Relay-SID"))
	token := strings.TrimSpace(r.Header.Get("X-Relay-Token"))
	role := strings.TrimSpace(r.Header.Get("X-Relay-Role"))
	version := strings.TrimSpace(r.Header.Get("X-Relay-Version"))

	var preJoin *joinMessage
	var respHeader http.Header
	if sid != "" || token != "" || role != "" || version != "" {
		preJoin = &joinMessage{
			SID:     sid,
			Token:   token,
			Role:    role,
			Version: version,
		}
		respHeader = http.Header{"X-Relay-Joined": []string{"1"}}
	}

	conn, err := s.upgrader.Upgrade(w, r, respHeader)
	if err != nil {
		return
	}
	s.sessions.HandleConnWithJoin(conn, preJoin)
}

func decodeJSONBody(w http.ResponseWriter, r *http.Request, dst any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 8192)
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil && !errors.Is(err, io.EOF) {
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "BAD_JSON"})
		return false
	}
	return true
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
