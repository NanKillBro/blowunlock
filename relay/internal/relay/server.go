package relay

import (
	"crypto/sha3"
	"crypto/subtle"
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

var hex64Re = regexp.MustCompile(`^[0-9A-F]{64}$`)

type WakePayload struct {
	Type      string `json:"type"`
	SessionID string `json:"sessionId"`
	RelayURL  string `json:"relayUrl"`
	JoinToken string `json:"joinToken"`
}

type WakeDispatcher interface {
	Wake(phoneID string, payload WakePayload) error
}

var ErrPhoneOffline = errors.New("phone not connected")

type WSWakeHub struct {
	mu           sync.RWMutex
	phones       map[string]*phoneWakeConn
	pingInterval time.Duration
}

type phoneWakeConn struct {
	conn *websocket.Conn
	mu   sync.Mutex
	done chan struct{}
}

func NewWSWakeHub(pingInterval time.Duration) *WSWakeHub {
	if pingInterval <= 0 {
		pingInterval = 60 * time.Second
	}
	return &WSWakeHub{
		phones:       make(map[string]*phoneWakeConn),
		pingInterval: pingInterval,
	}
}

func (w *WSWakeHub) ServePhone(phoneID string, conn *websocket.Conn) {
	conn.SetReadLimit(4096)
	p := &phoneWakeConn{conn: conn, done: make(chan struct{})}

	w.mu.Lock()
	if old, ok := w.phones[phoneID]; ok {
		close(old.done)
		_ = old.conn.Close()
	}
	w.phones[phoneID] = p
	w.mu.Unlock()

	defer func() {
		w.mu.Lock()
		if cur, ok := w.phones[phoneID]; ok && cur == p {
			delete(w.phones, phoneID)
		}
		w.mu.Unlock()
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
				p.mu.Lock()
				_ = p.conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
				err := p.conn.WriteMessage(websocket.PingMessage, nil)
				p.mu.Unlock()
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
		if msgType == websocket.TextMessage && strings.TrimSpace(string(raw)) == "ping" {
			p.mu.Lock()
			_ = p.conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
			_ = p.conn.WriteMessage(websocket.TextMessage, []byte("pong"))
			p.mu.Unlock()
			_ = conn.SetReadDeadline(time.Now().Add(w.pingInterval*2 + 15*time.Second))
		}
	}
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
	p.mu.Lock()
	defer p.mu.Unlock()
	_ = p.conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	if err := p.conn.WriteMessage(websocket.TextMessage, data); err != nil {
		_ = p.conn.Close()
		return ErrPhoneOffline
	}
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
	AdminSecret      string
	PublicWSURL      string
	TrustProxy       bool
	UnlockTTL        time.Duration
	PhoneJoinTimeout time.Duration
	PairingTTL       time.Duration
	PingInterval     time.Duration
	RatePerMinute    float64
	RateBurst        float64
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
	if cfg.PairingTTL <= 0 {
		cfg.PairingTTL = 120 * time.Second
	}
	if cfg.RatePerMinute <= 0 {
		cfg.RatePerMinute = 30
	}
	if cfg.RateBurst <= 0 {
		cfg.RateBurst = 10
	}
	wakeHub := NewWSWakeHub(cfg.PingInterval)
	return &Server{
		cfg:      cfg,
		tokens:   tokens,
		sessions: NewSessionHub(),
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
		s.waker = NewHybridWakeDispatcher(s.wakeHub, fcm)
	}
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", s.handleHealth)
	mux.HandleFunc("POST /rest/pcbu/pollCloudPairing", s.handlePollCloudPairing)
	mux.HandleFunc("POST /rest/pcbu/cloudUnlock", s.handleCloudUnlock)
	mux.HandleFunc("GET /relay", s.handleRelayWS)
	mux.HandleFunc("GET /api/phone/ws", s.handlePhoneWakeWS)
	mux.HandleFunc("POST /api/phone/pair/claim", s.handleClaimPairing)
	mux.HandleFunc("POST /api/phone/tokens/revoke", s.handleRevokeToken)
	mux.HandleFunc("POST /api/phone/fcm/register", s.handleRegisterFCM)
	mux.HandleFunc("POST /api/phone/fcm/unregister", s.handleUnregisterFCM)
	return mux
}

func (s *Server) handleHealth(w http.ResponseWriter, _ *http.Request) {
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
	err = s.waker.Wake(phoneID, WakePayload{
		Type:      "unlock_wake",
		SessionID: sess.ID,
		RelayURL:  relayURL,
		JoinToken: sess.PhoneJoinToken,
	})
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
	conn, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	s.wakeHub.ServePhone(phoneID, conn)
}

func (s *Server) handleRelayWS(w http.ResponseWriter, r *http.Request) {
	conn, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	s.sessions.HandleConn(conn)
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
