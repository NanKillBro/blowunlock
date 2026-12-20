package relay

import (
	"bytes"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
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

func TestFCMWakeAndHybridFallback(t *testing.T) {
	var oauthCalls atomic.Int32
	var fcmCalls atomic.Int32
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
			fcmCalls.Add(1)
			lastAuth = r.Header.Get("Authorization")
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
			lastMsg = body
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

	// Trigger cloudUnlock while phone WS is offline -> should wake via FCM!
	unlockResp, err := http.Post(ts.URL+"/rest/pcbu/cloudUnlock", "application/json", bytes.NewBufferString(`{"token":"`+cloudToken+`"}`))
	if err != nil {
		t.Fatalf("cloudUnlock post: %v", err)
	}
	defer unlockResp.Body.Close()
	if unlockResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 OK via FCM wake, got %d", unlockResp.StatusCode)
	}

	if fcmCalls.Load() != 1 || oauthCalls.Load() != 1 {
		t.Fatalf("expected 1 fcm + 1 oauth call, got fcm=%d oauth=%d", fcmCalls.Load(), oauthCalls.Load())
	}
	if lastAuth != "Bearer ya29.mock-access-token" {
		t.Fatalf("unexpected auth header: %q", lastAuth)
	}

	// Verify relayUrl is NOT leaked to Google in FCM data payload
	msg := lastMsg["message"].(map[string]any)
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
	if oauthCalls.Load() != 1 || fcmCalls.Load() != 2 {
		t.Fatalf("expected cached oauth token (1 oauth, 2 fcm), got oauth=%d fcm=%d", oauthCalls.Load(), fcmCalls.Load())
	}

	// Unregistered FCM token gets purged automatically and returns 424
	returnUnregistered.Store(true)
	unlockResp3, err := http.Post(ts.URL+"/rest/pcbu/cloudUnlock", "application/json", bytes.NewBufferString(`{"token":"`+cloudToken+`"}`))
	if err != nil {
		t.Fatalf("third unlock failed: %v", err)
	}
	_ = unlockResp3.Body.Close()
	if unlockResp3.StatusCode != http.StatusFailedDependency {
		t.Fatalf("expected 424 when FCM token unregistered, got %d", unlockResp3.StatusCode)
	}
	if _, ok := fcmStore.Lookup("phone-fcm-1"); ok {
		t.Fatalf("expected unregistered fcm token to be removed from store")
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
