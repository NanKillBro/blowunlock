package relay

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"blowunlock/relay/internal/store"
	"github.com/gorilla/websocket"
)

func generateTestServiceAccountJSON(t *testing.T, tokenURI string) []byte {
	t.Helper()
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatalf("generate rsa key: %v", err)
	}
	pkcs8, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		t.Fatalf("marshal pkcs8: %v", err)
	}
	pemBytes := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: pkcs8})
	sa := ServiceAccount{
		ProjectID:   "test-blowunlock-proj",
		ClientEmail: "fcm-sender@test-blowunlock-proj.iam.gserviceaccount.com",
		PrivateKey:  string(pemBytes),
		TokenURI:    tokenURI,
	}
	raw, err := json.Marshal(sa)
	if err != nil {
		t.Fatalf("marshal sa: %v", err)
	}
	return raw
}

func waitForCondition(t *testing.T, timeout time.Duration, fn func() bool, desc string) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if fn() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for: %s", desc)
}

func TestFCMWakeAndHybridFallback(t *testing.T) {
	var oauthCalls atomic.Int32
	var fcmCalls atomic.Int32
	var fcmDelayMs atomic.Int64
	var mu sync.Mutex
	var lastAuth string
	var lastMsg map[string]any
	returnUnregistered := atomic.Bool{}

	mockGoogle := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/token":
			oauthCalls.Add(1)
			if err := r.ParseForm(); err != nil {
				http.Error(w, "bad form", http.StatusBadRequest)
				return
			}
			assertion := r.FormValue("assertion")
			if strings.Count(assertion, ".") != 2 {
				http.Error(w, "invalid jwt", http.StatusBadRequest)
				return
			}
			writeJSON(w, http.StatusOK, map[string]any{
				"access_token": "ya29.mock-access-token",
				"expires_in":   3600,
			})
		case "/v1/projects/test-blowunlock-proj/messages:send":
			if d := fcmDelayMs.Load(); d > 0 {
				time.Sleep(time.Duration(d) * time.Millisecond)
			}
			fcmCalls.Add(1)
			mu.Lock()
			lastAuth = r.Header.Get("Authorization")
			mu.Unlock()
			if returnUnregistered.Load() {
				w.WriteHeader(http.StatusNotFound)
				_, _ = w.Write([]byte(`{"error":{"status":"NOT_FOUND","details":[{"errorCode":"UNREGISTERED"}]}}`))
				return
			}
			var body map[string]any
			if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
				http.Error(w, "bad json", http.StatusBadRequest)
				return
			}
			mu.Lock()
			lastMsg = body
			mu.Unlock()
			writeJSON(w, http.StatusOK, map[string]string{"name": "projects/test/messages/1"})
		default:
			http.NotFound(w, r)
		}
	}))
	defer mockGoogle.Close()

	dir := t.TempDir()
	tokens, err := store.NewTokenStore(filepath.Join(dir, "tokens.json"))
	if err != nil {
		t.Fatalf("token store: %v", err)
	}
	fcmStore, err := store.NewFCMStore(filepath.Join(dir, "fcm_tokens.json"))
	if err != nil {
		t.Fatalf("fcm store: %v", err)
	}

	saJSON := generateTestServiceAccountJSON(t, mockGoogle.URL+"/token")
	fcmDisp, err := NewFCMDispatcherFromJSON(saJSON, fcmStore, mockGoogle.URL, mockGoogle.Client())
	if err != nil {
		t.Fatalf("new fcm dispatcher: %v", err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	fcmDisp.StartTokenRefresher(ctx)
	waitForCondition(t, 2*time.Second, func() bool { return oauthCalls.Load() == 1 }, "initial oauth token warm-up")

	const adminSecret = "test-admin-secret-at-least-24-chars"
	srv := NewServer(Config{
		AdminSecret:   adminSecret,
		RatePerMinute: 600,
		RateBurst:     100,
	}, tokens)
	srv.SetFCM(fcmStore, fcmDisp)

	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	cloudToken, err := tokens.Issue("phone-fcm-1")
	if err != nil {
		t.Fatalf("issue token: %v", err)
	}

	// Register FCM token with admin auth
	regBody := `{"phoneId":"phone-fcm-1","fcmToken":"fcm-device-tok-abc"}`
	req, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/phone/fcm/register", bytes.NewBufferString(regBody))
	req.Header.Set("Authorization", "Bearer "+adminSecret)
	resp, err := http.DefaultClient.Do(req)
	if err != nil || resp.StatusCode != http.StatusOK {
		t.Fatalf("register fcm failed: err=%v status=%v", err, resp)
	}
	_ = resp.Body.Close()

	// Trigger cloudUnlock while FCM has a 250ms delay -> HTTP 200 must return immediately (async FCM)
	fcmDelayMs.Store(250)
	start := time.Now()
	unlockResp, err := http.Post(ts.URL+"/rest/pcbu/cloudUnlock", "application/json", bytes.NewBufferString(`{"token":"`+cloudToken+`"}`))
	elapsed := time.Since(start)
	if err != nil {
		t.Fatalf("cloudUnlock post: %v", err)
	}
	defer unlockResp.Body.Close()
	if unlockResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 OK via async FCM wake, got %d", unlockResp.StatusCode)
	}
	if elapsed >= 200*time.Millisecond {
		t.Fatalf("cloudUnlock blocked on FCM (%v); expected async return", elapsed)
	}

	waitForCondition(t, 2*time.Second, func() bool { return fcmCalls.Load() == 1 }, "async FCM send #1")
	fcmDelayMs.Store(0)

	if oauthCalls.Load() != 1 {
		t.Fatalf("expected 1 warm oauth call, got %d", oauthCalls.Load())
	}
	mu.Lock()
	gotAuth := lastAuth
	gotMsg := lastMsg
	mu.Unlock()
	if gotAuth != "Bearer ya29.mock-access-token" {
		t.Fatalf("unexpected auth header: %q", gotAuth)
	}

	// Verify relayUrl is NOT leaked to Google in FCM data payload
	msg := gotMsg["message"].(map[string]any)
	data := msg["data"].(map[string]any)
	if _, leaked := data["relayUrl"]; leaked {
		t.Fatalf("relayUrl must NOT be sent in FCM payload")
	}
	if data["type"] != "unlock_wake" || data["sessionId"] == "" || data["joinToken"] == "" {
		t.Fatalf("unexpected fcm data payload: %#v", data)
	}

	// Second unlock reuses cached OAuth token (oauthCalls stays 1)
	unlockResp2, err := http.Post(ts.URL+"/rest/pcbu/cloudUnlock", "application/json", bytes.NewBufferString(`{"token":"`+cloudToken+`"}`))
	if err != nil || unlockResp2.StatusCode != http.StatusOK {
		t.Fatalf("second unlock failed: %v", err)
	}
	_ = unlockResp2.Body.Close()
	waitForCondition(t, 2*time.Second, func() bool { return fcmCalls.Load() == 2 }, "async FCM send #2")
	if oauthCalls.Load() != 1 {
		t.Fatalf("expected cached oauth token (1 oauth), got %d", oauthCalls.Load())
	}

	// Unregistered FCM token gets purged asynchronously, tombstones session with 4003 for PC,
	// and subsequent cloudUnlock returns 424 immediately.
	returnUnregistered.Store(true)
	unlockResp3, err := http.Post(ts.URL+"/rest/pcbu/cloudUnlock", "application/json", bytes.NewBufferString(`{"token":"`+cloudToken+`"}`))
	if err != nil || unlockResp3.StatusCode != http.StatusOK {
		t.Fatalf("third unlock initial response failed: err=%v resp=%v", err, unlockResp3)
	}
	var u3 struct {
		SessionID string `json:"sessionId"`
		RelayURL  string `json:"relayUrl"`
		JoinToken string `json:"joinToken"`
	}
	_ = json.NewDecoder(unlockResp3.Body).Decode(&u3)
	_ = unlockResp3.Body.Close()

	waitForCondition(t, 2*time.Second, func() bool {
		_, ok := fcmStore.Lookup("phone-fcm-1")
		return !ok
	}, "unregistered fcm token purged")

	// Even if PC connects AFTER async FCM already expired the session, tombstone returns 4003 (not 4002).
	pcConn, _, err := websocket.DefaultDialer.Dial(u3.RelayURL, nil)
	if err != nil {
		t.Fatalf("dial relay after unregistered tombstone: %v", err)
	}
	defer pcConn.Close()
	_ = pcConn.WriteJSON(map[string]string{
		"sid":     u3.SessionID,
		"token":   u3.JoinToken,
		"role":    "pc",
		"version": RelayProtocolVersion,
	})
	_ = pcConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, _, err = pcConn.ReadMessage()
	if !websocket.IsCloseError(err, CloseCodePeerUnavail) {
		t.Fatalf("expected tombstone close code %d, got %v", CloseCodePeerUnavail, err)
	}

	// Next cloudUnlock sees no token in store and fails synchronously with 424.
	unlockResp4, err := http.Post(ts.URL+"/rest/pcbu/cloudUnlock", "application/json", bytes.NewBufferString(`{"token":"`+cloudToken+`"}`))
	if err != nil {
		t.Fatalf("fourth unlock failed: %v", err)
	}
	_ = unlockResp4.Body.Close()
	if unlockResp4.StatusCode != http.StatusFailedDependency {
		t.Fatalf("expected 424 after token purge, got %d", unlockResp4.StatusCode)
	}
}

func TestPhoneJoinTimeoutClosesPCWith4003(t *testing.T) {
	dir := t.TempDir()
	tokens, err := store.NewTokenStore(filepath.Join(dir, "tokens.json"))
	if err != nil {
		t.Fatalf("token store: %v", err)
	}
	fcmStore, err := store.NewFCMStore(filepath.Join(dir, "fcm_tokens.json"))
	if err != nil {
		t.Fatalf("fcm store: %v", err)
	}

	mockGoogle := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/token":
			writeJSON(w, http.StatusOK, map[string]any{"access_token": "tok", "expires_in": 3600})
		default:
			writeJSON(w, http.StatusOK, map[string]string{"name": "projects/test/messages/1"})
		}
	}))
	defer mockGoogle.Close()

	saJSON := generateTestServiceAccountJSON(t, mockGoogle.URL+"/token")
	fcmDisp, err := NewFCMDispatcherFromJSON(saJSON, fcmStore, mockGoogle.URL, mockGoogle.Client())
	if err != nil {
		t.Fatalf("new fcm dispatcher: %v", err)
	}

	srv := NewServer(Config{
		AdminSecret:      "test-admin-secret-at-least-24-chars",
		UnlockTTL:        30 * time.Second,
		PhoneJoinTimeout: 200 * time.Millisecond,
		RatePerMinute:    600,
		RateBurst:        100,
	}, tokens)
	srv.SetFCM(fcmStore, fcmDisp)

	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	cloudToken, _ := tokens.Issue("offline-phone")
	_ = fcmStore.Register("offline-phone", "fcm-tok-offline")

	resp, err := http.Post(ts.URL+"/rest/pcbu/cloudUnlock", "application/json", bytes.NewBufferString(`{"token":"`+cloudToken+`"}`))
	if err != nil || resp.StatusCode != http.StatusOK {
		t.Fatalf("cloudUnlock failed: err=%v resp=%v", err, resp)
	}
	var unlock struct {
		SessionID string `json:"sessionId"`
		RelayURL  string `json:"relayUrl"`
		JoinToken string `json:"joinToken"`
	}
	_ = json.NewDecoder(resp.Body).Decode(&unlock)
	_ = resp.Body.Close()

	pcConn, _, err := websocket.DefaultDialer.Dial(unlock.RelayURL, nil)
	if err != nil {
		t.Fatalf("dial relay: %v", err)
	}
	defer pcConn.Close()

	_ = pcConn.WriteJSON(map[string]string{
		"sid":     unlock.SessionID,
		"token":   unlock.JoinToken,
		"role":    "pc",
		"version": RelayProtocolVersion,
	})

	_ = pcConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, _, err = pcConn.ReadMessage()
	if !websocket.IsCloseError(err, CloseCodePeerUnavail) {
		t.Fatalf("expected close code %d when offline phone never joins, got %v", CloseCodePeerUnavail, err)
	}
}

func TestDirectWSMultiplexAndConcurrentSessions(t *testing.T) {
	dir := t.TempDir()
	tokens, err := store.NewTokenStore(filepath.Join(dir, "tokens.json"))
	if err != nil {
		t.Fatal(err)
	}
	const adminSecret = "test-admin-secret-at-least-24-chars"
	srv := NewServer(Config{
		AdminSecret:        adminSecret,
		UnlockTTL:          15 * time.Second,
		PhoneJoinTimeout:   5 * time.Second,
		WSDirectAckTimeout: 500 * time.Millisecond,
		RatePerMinute:      600,
		RateBurst:          100,
	}, tokens)
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	cloudToken, _ := tokens.Issue("phone-direct-1")

	wsURL := strings.Replace(ts.URL, "http://", "ws://", 1) + "/api/phone/ws?phoneId=phone-direct-1&direct=1"
	wakeConn, resp, err := websocket.DefaultDialer.Dial(wsURL, http.Header{
		"Authorization": []string{"Bearer " + adminSecret},
	})
	if err != nil {
		t.Fatalf("dial direct wake ws: %v", err)
	}
	defer wakeConn.Close()
	if resp.Header.Get("X-Direct-Relay") != "1" {
		t.Fatalf("expected X-Direct-Relay: 1 response header")
	}

	// Start 2 overlapping unlock sessions on the same persistent WS connection.
	startUnlock := func() (sid, relayURL, pcTok string) {
		r, err := http.Post(ts.URL+"/rest/pcbu/cloudUnlock", "application/json", bytes.NewBufferString(`{"token":"`+cloudToken+`"}`))
		if err != nil || r.StatusCode != http.StatusOK {
			t.Fatalf("cloudUnlock failed: err=%v resp=%v", err, r)
		}
		var out struct {
			SessionID string `json:"sessionId"`
			RelayURL  string `json:"relayUrl"`
			JoinToken string `json:"joinToken"`
		}
		_ = json.NewDecoder(r.Body).Decode(&out)
		_ = r.Body.Close()
		return out.SessionID, out.RelayURL, out.JoinToken
	}

	sid1, relayURL1, pcTok1 := startUnlock()
	sid2, relayURL2, pcTok2 := startUnlock()

	// Phone receives both direct wakes and ACKs both.
	wakes := make(map[string]WakePayload)
	for i := 0; i < 2; i++ {
		_, raw, err := wakeConn.ReadMessage()
		if err != nil {
			t.Fatalf("read wake %d: %v", i, err)
		}
		var w WakePayload
		if err := json.Unmarshal(raw, &w); err != nil {
			t.Fatal(err)
		}
		if !w.Direct {
			t.Fatalf("expected direct=true on wake: %+v", w)
		}
		wakes[w.SessionID] = w
	}
	if _, ok := wakes[sid1]; !ok {
		t.Fatalf("missing wake for sid1")
	}
	if _, ok := wakes[sid2]; !ok {
		t.Fatalf("missing wake for sid2")
	}

	// PC1 sends frame BEFORE phone ACKs (tests early buffering into direct peer).
	pc1, _, err := websocket.DefaultDialer.Dial(relayURL1, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer pc1.Close()
	_ = pc1.WriteJSON(map[string]string{"sid": sid1, "token": pcTok1, "role": "pc", "version": RelayProtocolVersion})
	req1 := []byte("pc1-encrypted-0xB1")
	_ = pc1.WriteMessage(websocket.BinaryMessage, req1)

	pc2, _, err := websocket.DefaultDialer.Dial(relayURL2, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer pc2.Close()
	_ = pc2.WriteJSON(map[string]string{"sid": sid2, "token": pcTok2, "role": "pc", "version": RelayProtocolVersion})
	req2 := []byte("pc2-encrypted-0xB1")
	_ = pc2.WriteMessage(websocket.BinaryMessage, req2)

	time.Sleep(40 * time.Millisecond)

	// Phone ACKs both sessions with valid tokens (bad token first must be ignored!).
	_ = wakeConn.WriteJSON(map[string]string{"type": "unlock_ack", "sessionId": sid1, "joinToken": "wrong-token"})
	_ = wakeConn.WriteJSON(map[string]string{"type": "unlock_ack", "sessionId": sid1, "joinToken": wakes[sid1].JoinToken})
	_ = wakeConn.WriteJSON(map[string]string{"type": "unlock_ack", "sessionId": sid2, "joinToken": wakes[sid2].JoinToken})

	// Phone receives both frames over the same persistent WS and replies in reverse order.
	gotFrames := make(map[string][]byte)
	for len(gotFrames) < 2 {
		_ = wakeConn.SetReadDeadline(time.Now().Add(2 * time.Second))
		_, raw, err := wakeConn.ReadMessage()
		if err != nil {
			t.Fatalf("read direct frame: %v", err)
		}
		var env phoneWSRelayFrame
		if err := json.Unmarshal(raw, &env); err != nil {
			t.Fatal(err)
		}
		if env.Type != "relay_frame" {
			t.Fatalf("unexpected direct message type: %s", env.Type)
		}
		decoded, err := base64.StdEncoding.DecodeString(env.DataB64)
		if err != nil {
			t.Fatal(err)
		}
		gotFrames[env.SessionID] = decoded
	}
	if !bytes.Equal(gotFrames[sid1], req1) || !bytes.Equal(gotFrames[sid2], req2) {
		t.Fatalf("direct frame mismatch: got1=%q got2=%q", gotFrames[sid1], gotFrames[sid2])
	}

	reply1 := []byte("phone-reply-1")
	reply2 := []byte("phone-reply-2")
	_ = wakeConn.WriteJSON(phoneWSRelayFrame{Type: "relay_frame", SessionID: sid2, DataB64: base64.StdEncoding.EncodeToString(reply2)})
	_ = wakeConn.WriteJSON(phoneWSRelayFrame{Type: "relay_frame", SessionID: sid1, DataB64: base64.StdEncoding.EncodeToString(reply1)})

	_ = pc2.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, got2, err := pc2.ReadMessage()
	if err != nil || !bytes.Equal(got2, reply2) {
		t.Fatalf("pc2 reply mismatch: err=%v got=%q", err, got2)
	}
	_ = pc1.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, got1, err := pc1.ReadMessage()
	if err != nil || !bytes.Equal(got1, reply1) {
		t.Fatalf("pc1 reply mismatch: err=%v got=%q", err, got1)
	}
}

func TestZombieDirectWSFallsBackToFCMAndHeaderJoin(t *testing.T) {
	dir := t.TempDir()
	tokens, err := store.NewTokenStore(filepath.Join(dir, "tokens.json"))
	if err != nil {
		t.Fatal(err)
	}
	fcmStore, err := store.NewFCMStore(filepath.Join(dir, "fcm_tokens.json"))
	if err != nil {
		t.Fatal(err)
	}

	fcmWakeCh := make(chan map[string]string, 1)
	mockGoogle := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/token":
			writeJSON(w, http.StatusOK, map[string]any{"access_token": "tok", "expires_in": 3600})
		default:
			var body struct {
				Message struct {
					Data map[string]string `json:"data"`
				} `json:"message"`
			}
			_ = json.NewDecoder(r.Body).Decode(&body)
			select {
			case fcmWakeCh <- body.Message.Data:
			default:
			}
			writeJSON(w, http.StatusOK, map[string]string{"name": "projects/test/messages/1"})
		}
	}))
	defer mockGoogle.Close()

	saJSON := generateTestServiceAccountJSON(t, mockGoogle.URL+"/token")
	fcmDisp, err := NewFCMDispatcherFromJSON(saJSON, fcmStore, mockGoogle.URL, mockGoogle.Client())
	if err != nil {
		t.Fatal(err)
	}

	const adminSecret = "test-admin-secret-at-least-24-chars"
	srv := NewServer(Config{
		AdminSecret:        adminSecret,
		UnlockTTL:          15 * time.Second,
		PhoneJoinTimeout:   5 * time.Second,
		WSDirectAckTimeout: 120 * time.Millisecond,
		RatePerMinute:      600,
		RateBurst:          100,
	}, tokens)
	srv.SetFCM(fcmStore, fcmDisp)

	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	cloudToken, _ := tokens.Issue("zombie-phone")
	_ = fcmStore.Register("zombie-phone", "fcm-tok-zombie")

	// Phone opens direct WS but simulates a zombie socket by NEVER sending unlock_ack.
	wsURL := strings.Replace(ts.URL, "http://", "ws://", 1) + "/api/phone/ws?phoneId=zombie-phone&direct=1"
	zombieConn, _, err := websocket.DefaultDialer.Dial(wsURL, http.Header{
		"Authorization": []string{"Bearer " + adminSecret},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer zombieConn.Close()

	// PC starts cloudUnlock and sends 0xB1.
	r, err := http.Post(ts.URL+"/rest/pcbu/cloudUnlock", "application/json", bytes.NewBufferString(`{"token":"`+cloudToken+`"}`))
	if err != nil || r.StatusCode != http.StatusOK {
		t.Fatalf("cloudUnlock failed: err=%v resp=%v", err, r)
	}
	var unlock struct {
		SessionID string `json:"sessionId"`
		RelayURL  string `json:"relayUrl"`
		JoinToken string `json:"joinToken"`
	}
	_ = json.NewDecoder(r.Body).Decode(&unlock)
	_ = r.Body.Close()

	pcConn, _, err := websocket.DefaultDialer.Dial(unlock.RelayURL, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer pcConn.Close()
	_ = pcConn.WriteJSON(map[string]string{
		"sid":     unlock.SessionID,
		"token":   unlock.JoinToken,
		"role":    "pc",
		"version": RelayProtocolVersion,
	})
	reqFrame := []byte("pc-0xB1-after-zombie-fallback")
	_ = pcConn.WriteMessage(websocket.BinaryMessage, reqFrame)

	// Within ~120ms, relay evicts zombie WS and fires FCM fallback.
	var fcmData map[string]string
	select {
	case fcmData = <-fcmWakeCh:
	case <-time.After(2 * time.Second):
		t.Fatalf("expected FCM fallback after zombie WS ACK timeout")
	}

	// Zombie socket should be evicted from WSWakeHub.
	waitForCondition(t, 1*time.Second, func() bool { return !srv.wakeHub.IsOnline("zombie-phone") }, "zombie WS evicted")

	// Phone wakes from FCM and joins /relay using single-RTT HTTP Headers (no TEXT join frame!).
	joinHeaders := http.Header{
		"X-Relay-SID":     []string{fcmData["sessionId"]},
		"X-Relay-Token":   []string{fcmData["joinToken"]},
		"X-Relay-Role":    []string{"phone"},
		"X-Relay-Version": []string{RelayProtocolVersion},
	}
	phConn, phResp, err := websocket.DefaultDialer.Dial(unlock.RelayURL, joinHeaders)
	if err != nil {
		t.Fatalf("header-join dial failed: %v", err)
	}
	defer phConn.Close()
	if phResp.Header.Get("X-Relay-Joined") != "1" {
		t.Fatalf("expected X-Relay-Joined: 1 header")
	}

	// Buffered 0xB1 arrives immediately without sending any TEXT join frame!
	_ = phConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	mt, gotReq, err := phConn.ReadMessage()
	if err != nil || mt != websocket.BinaryMessage || !bytes.Equal(gotReq, reqFrame) {
		t.Fatalf("expected buffered frame via header join, got mt=%d err=%v data=%q", mt, err, gotReq)
	}

	replyFrame := []byte("phone-0xB2-via-header-join")
	_ = phConn.WriteMessage(websocket.BinaryMessage, replyFrame)
	_ = pcConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, gotReply, err := pcConn.ReadMessage()
	if err != nil || !bytes.Equal(gotReply, replyFrame) {
		t.Fatalf("pc reply mismatch: err=%v got=%q", err, gotReply)
	}
}

func TestDirectWSDisconnectBeforeAckFallsBackToFCM(t *testing.T) {
	dir := t.TempDir()
	tokens, err := store.NewTokenStore(filepath.Join(dir, "tokens.json"))
	if err != nil {
		t.Fatal(err)
	}
	fcmStore, err := store.NewFCMStore(filepath.Join(dir, "fcm_tokens.json"))
	if err != nil {
		t.Fatal(err)
	}

	fcmWakeCh := make(chan map[string]string, 1)
	mockGoogle := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/token":
			writeJSON(w, http.StatusOK, map[string]any{"access_token": "tok", "expires_in": 3600})
		default:
			var body struct {
				Message struct {
					Data map[string]string `json:"data"`
				} `json:"message"`
			}
			_ = json.NewDecoder(r.Body).Decode(&body)
			select {
			case fcmWakeCh <- body.Message.Data:
			default:
			}
			writeJSON(w, http.StatusOK, map[string]string{"name": "projects/test/messages/1"})
		}
	}))
	defer mockGoogle.Close()

	saJSON := generateTestServiceAccountJSON(t, mockGoogle.URL+"/token")
	fcmDisp, err := NewFCMDispatcherFromJSON(saJSON, fcmStore, mockGoogle.URL, mockGoogle.Client())
	if err != nil {
		t.Fatal(err)
	}

	const adminSecret = "test-admin-secret-at-least-24-chars"
	srv := NewServer(Config{
		AdminSecret:        adminSecret,
		UnlockTTL:          15 * time.Second,
		PhoneJoinTimeout:   5 * time.Second,
		WSDirectAckTimeout: 2 * time.Second, // long timeout to prove disconnect triggers immediate FCM
		RatePerMinute:      600,
		RateBurst:          100,
	}, tokens)
	srv.SetFCM(fcmStore, fcmDisp)

	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	cloudToken, _ := tokens.Issue("dropping-phone")
	_ = fcmStore.Register("dropping-phone", "fcm-tok-dropping")

	wsURL := strings.Replace(ts.URL, "http://", "ws://", 1) + "/api/phone/ws?phoneId=dropping-phone&direct=1"
	wsConn, _, err := websocket.DefaultDialer.Dial(wsURL, http.Header{
		"Authorization": []string{"Bearer " + adminSecret},
	})
	if err != nil {
		t.Fatal(err)
	}

	r, err := http.Post(ts.URL+"/rest/pcbu/cloudUnlock", "application/json", bytes.NewBufferString(`{"token":"`+cloudToken+`"}`))
	if err != nil || r.StatusCode != http.StatusOK {
		t.Fatalf("cloudUnlock failed: err=%v resp=%v", err, r)
	}
	_ = r.Body.Close()

	// Phone receives wake, then immediately disconnects WITHOUT sending unlock_ack (simulating Wi-Fi->4G drop).
	_, _, err = wsConn.ReadMessage()
	if err != nil {
		t.Fatalf("read wake: %v", err)
	}
	_ = wsConn.Close()

	// Must fall back to FCM promptly (well before the 2s WSDirectAckTimeout).
	select {
	case <-fcmWakeCh:
	case <-time.After(1 * time.Second):
		t.Fatalf("expected immediate FCM fallback when direct WS disconnects before ACK")
	}
}
