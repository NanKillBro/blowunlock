package relay_test

import (
	"bytes"
	"crypto/sha3"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"blowunlock/relay/internal/relay"
	"blowunlock/relay/internal/store"
	"github.com/gorilla/websocket"
)

const testAdminSecret = "super-secret-admin-key-for-tests-123456"

func newTestServer(t *testing.T, ratePerMin, burst float64) (*httptest.Server, string) {
	t.Helper()
	tokFile := filepath.Join(t.TempDir(), "tokens.json")
	ts, err := store.NewTokenStore(tokFile)
	if err != nil {
		t.Fatalf("new token store: %v", err)
	}
	srv := relay.NewServer(relay.Config{
		AdminSecret:   testAdminSecret,
		UnlockTTL:     10 * time.Second,
		PairingTTL:    10 * time.Second,
		PingInterval:  30 * time.Second,
		RatePerMinute: ratePerMin,
		RateBurst:     burst,
	}, ts)
	httpSrv := httptest.NewServer(srv.Handler())
	t.Cleanup(httpSrv.Close)
	return httpSrv, tokFile
}

func postJSON(t *testing.T, url string, bearer string, body any) *http.Response {
	t.Helper()
	b, _ := json.Marshal(body)
	req, err := http.NewRequest(http.MethodPost, url, bytes.NewReader(b))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/json")
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	return resp
}

func dialWS(t *testing.T, url string, header http.Header) (*websocket.Conn, *http.Response, error) {
	t.Helper()
	wsURL := strings.Replace(url, "http://", "ws://", 1)
	return websocket.DefaultDialer.Dial(wsURL, header)
}

func TestCloudPairingAndUnlockEndToEndWithEarlyBuffering(t *testing.T) {
	ts, tokFile := newTestServer(t, 600, 100)

	// 1. PC polls before phone claims -> 204
	pollSecret := "0123456789abcdef0123456789abcdef0123456789abcdef"
	resp := postJSON(t, ts.URL+"/rest/pcbu/pollCloudPairing", "", map[string]string{"pollSecret": pollSecret})
	if resp.StatusCode != http.StatusNoContent {
		t.Fatalf("expected 204 before claim, got %d", resp.StatusCode)
	}
	_ = resp.Body.Close()

	// 2. Phone computes serverId = UPPER_HEX(SHA3-256(pollSecret)) and claims
	sum := sha3.Sum256([]byte(pollSecret))
	serverID := strings.ToUpper(hex.EncodeToString(sum[:]))

	resp = postJSON(t, ts.URL+"/api/phone/pair/claim", testAdminSecret, map[string]string{
		"serverId": serverID,
		"phoneId":  "pixel-test-1",
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on claim, got %d", resp.StatusCode)
	}
	var claimResp struct {
		SessionID  string `json:"sessionId"`
		RelayURL   string `json:"relayUrl"`
		JoinToken  string `json:"joinToken"`
		CloudToken string `json:"cloudToken"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&claimResp); err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()

	// Verify tokens.json does NOT contain plaintext cloudToken
	rawFile, err := os.ReadFile(tokFile)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(rawFile), claimResp.CloudToken) {
		t.Fatalf("SECURITY FAILURE: plaintext cloudToken found on disk")
	}

	// 3. PC polls after claim -> 200 with PC join token (different from phone join token)
	resp = postJSON(t, ts.URL+"/rest/pcbu/pollCloudPairing", "", map[string]string{"pollSecret": pollSecret})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 after claim, got %d", resp.StatusCode)
	}
	var pollResp struct {
		Result    string `json:"result"`
		SessionID string `json:"sessionId"`
		RelayURL  string `json:"relayUrl"`
		JoinToken string `json:"joinToken"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&pollResp); err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if pollResp.Result != "OK" || pollResp.SessionID != claimResp.SessionID {
		t.Fatalf("unexpected poll response: %+v", pollResp)
	}
	if pollResp.JoinToken == claimResp.JoinToken {
		t.Fatalf("PC and phone join tokens must be distinct")
	}

	// 4. Second poll must be 204 (one-time claim)
	resp = postJSON(t, ts.URL+"/rest/pcbu/pollCloudPairing", "", map[string]string{"pollSecret": pollSecret})
	if resp.StatusCode != http.StatusNoContent {
		t.Fatalf("expected 204 on replay poll, got %d", resp.StatusCode)
	}
	_ = resp.Body.Close()

	// 5. Unlock before phone is online -> 424 PhoneUnreachable
	resp = postJSON(t, ts.URL+"/rest/pcbu/cloudUnlock", "", map[string]string{"token": claimResp.CloudToken})
	if resp.StatusCode != http.StatusFailedDependency {
		t.Fatalf("expected 424 when phone offline, got %d", resp.StatusCode)
	}
	_ = resp.Body.Close()

	// 6. Phone connects to wake WS
	wakeHdr := http.Header{"Authorization": []string{"Bearer " + testAdminSecret}}
	wakeConn, _, err := dialWS(t, ts.URL+"/api/phone/ws?phoneId=pixel-test-1", wakeHdr)
	if err != nil {
		t.Fatalf("wake ws dial: %v", err)
	}
	defer wakeConn.Close()

	// 7. PC requests cloudUnlock -> 200
	resp = postJSON(t, ts.URL+"/rest/pcbu/cloudUnlock", "", map[string]string{"token": claimResp.CloudToken})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on cloudUnlock, got %d", resp.StatusCode)
	}
	var unlockResp struct {
		SessionID string `json:"sessionId"`
		RelayURL  string `json:"relayUrl"`
		JoinToken string `json:"joinToken"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&unlockResp); err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()

	// Phone receives wake payload
	_, wakeRaw, err := wakeConn.ReadMessage()
	if err != nil {
		t.Fatalf("read wake: %v", err)
	}
	var wake relay.WakePayload
	if err := json.Unmarshal(wakeRaw, &wake); err != nil {
		t.Fatal(err)
	}
	if wake.SessionID != unlockResp.SessionID {
		t.Fatalf("wake session mismatch")
	}

	// 8. PC joins relay FIRST and sends an encrypted binary packet BEFORE phone joins
	pcConn, _, err := dialWS(t, unlockResp.RelayURL, nil)
	if err != nil {
		t.Fatalf("pc relay dial: %v", err)
	}
	defer pcConn.Close()
	if err := pcConn.WriteJSON(map[string]string{
		"sid":     unlockResp.SessionID,
		"token":   unlockResp.JoinToken,
		"role":    "pc",
		"version": "1.0.0",
	}); err != nil {
		t.Fatal(err)
	}
	pcPayload := []byte{0xDB, 0x06, 0x5A, 0xC7, 0xAF, 0xDF, 0xA4, 0xCC, 0x00, 0xB1, 0x00, 0x04, 't', 'e', 's', 't'}
	if err := pcConn.WriteMessage(websocket.BinaryMessage, pcPayload); err != nil {
		t.Fatal(err)
	}

	// Small pause to make sure PC's frame lands in the relay buffer before phone joins
	time.Sleep(50 * time.Millisecond)

	// 9. Phone joins relay and receives buffered PC binary packet, then replies
	phConn, _, err := dialWS(t, wake.RelayURL, nil)
	if err != nil {
		t.Fatalf("phone relay dial: %v", err)
	}
	defer phConn.Close()
	if err := phConn.WriteJSON(map[string]string{
		"sid":     wake.SessionID,
		"token":   wake.JoinToken,
		"role":    "phone",
		"version": "1.0.0",
	}); err != nil {
		t.Fatal(err)
	}
	mt, gotFromPC, err := phConn.ReadMessage()
	if err != nil || mt != websocket.BinaryMessage || !bytes.Equal(gotFromPC, pcPayload) {
		t.Fatalf("buffered relay frame mismatch: mt=%d err=%v got=%x", mt, err, gotFromPC)
	}

	phoneReply := []byte{0xDB, 0x06, 0x5A, 0xC7, 0xAF, 0xDF, 0xA4, 0xCC, 0x00, 0xB2, 0x00, 0x02, 'o', 'k'}
	if err := phConn.WriteMessage(websocket.BinaryMessage, phoneReply); err != nil {
		t.Fatal(err)
	}
	mt, gotFromPhone, err := pcConn.ReadMessage()
	if err != nil || mt != websocket.BinaryMessage || !bytes.Equal(gotFromPhone, phoneReply) {
		t.Fatalf("phone reply mismatch: mt=%d err=%v got=%x", mt, err, gotFromPhone)
	}

	// 10. Revoke token -> subsequent unlock must return 410 Gone
	resp = postJSON(t, ts.URL+"/api/phone/tokens/revoke", testAdminSecret, map[string]string{"token": claimResp.CloudToken})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on revoke, got %d", resp.StatusCode)
	}
	_ = resp.Body.Close()

	resp = postJSON(t, ts.URL+"/rest/pcbu/cloudUnlock", "", map[string]string{"token": claimResp.CloudToken})
	if resp.StatusCode != http.StatusGone {
		t.Fatalf("expected 410 after revoke, got %d", resp.StatusCode)
	}
	_ = resp.Body.Close()
}

func TestSecurityControls(t *testing.T) {
	ts, _ := newTestServer(t, 600, 100)

	// 1. Unauthenticated claim / revoke / wake WS must be rejected
	resp := postJSON(t, ts.URL+"/api/phone/pair/claim", "wrong-secret", map[string]string{
		"serverId": strings.Repeat("A", 64),
		"phoneId":  "p1",
	})
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 for bad bearer on claim, got %d", resp.StatusCode)
	}
	_ = resp.Body.Close()

	_, wsResp, err := dialWS(t, ts.URL+"/api/phone/ws?phoneId=p1", nil)
	if err == nil || wsResp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 on unauthenticated wake WS")
	}

	// Authenticated ping succeeds, unauthenticated ping returns 401
	pingReqBad, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/phone/ping", nil)
	pingRespBad, err := http.DefaultClient.Do(pingReqBad)
	if err != nil || pingRespBad.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 on unauthenticated /api/phone/ping")
	}
	_ = pingRespBad.Body.Close()
	pingReqOK, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/phone/ping", nil)
	pingReqOK.Header.Set("Authorization", "Bearer "+testAdminSecret)
	pingRespOK, err := http.DefaultClient.Do(pingReqOK)
	if err != nil || pingRespOK.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on authenticated /api/phone/ping")
	}
	_ = pingRespOK.Body.Close()

	// 2. Browser Origin header blocked (CSWSH defense)
	_, wsResp, err = dialWS(t, ts.URL+"/relay", http.Header{"Origin": []string{"https://evil.example"}})
	if err == nil || wsResp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 for cross-origin browser WebSocket upgrade")
	}

	// 3. Unsupported relay version returns custom close code 4001
	c, _, err := dialWS(t, ts.URL+"/relay", nil)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = c.WriteJSON(map[string]string{"sid": "abc", "token": "def", "role": "pc", "version": "9.9.9"})
	_, _, err = c.ReadMessage()
	var ce *websocket.CloseError
	if err == nil {
		t.Fatalf("expected close error on bad version")
	}
	if !websocket.IsCloseError(err, relay.CloseCodeBadVersion) {
		t.Fatalf("expected close code %d, got %v (%T)", relay.CloseCodeBadVersion, err, ce)
	}

	// 4. Role token isolation: PC cannot join with phone token
	sum := sha3.Sum256([]byte("test-secret-for-role-isolation-12345"))
	serverID := strings.ToUpper(hex.EncodeToString(sum[:]))
	resp = postJSON(t, ts.URL+"/api/phone/pair/claim", testAdminSecret, map[string]string{
		"serverId": serverID,
		"phoneId":  "p2",
	})
	var claim struct {
		SessionID string `json:"sessionId"`
		RelayURL  string `json:"relayUrl"`
		JoinToken string `json:"joinToken"`
	}
	_ = json.NewDecoder(resp.Body).Decode(&claim)
	_ = resp.Body.Close()

	badPC, _, err := dialWS(t, claim.RelayURL, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer badPC.Close()
	// Attempt to impersonate PC using phone's join token
	_ = badPC.WriteJSON(map[string]string{
		"sid":     claim.SessionID,
		"token":   claim.JoinToken,
		"role":    "pc",
		"version": "1.0.0",
	})
	if _, _, err := badPC.ReadMessage(); err == nil {
		t.Fatalf("expected PC impersonation with phone token to be closed")
	}
}

func TestRateLimiting(t *testing.T) {
	ts, _ := newTestServer(t, 60, 2)
	got429 := false
	for i := 0; i < 6; i++ {
		resp := postJSON(t, ts.URL+"/rest/pcbu/cloudUnlock", "", map[string]string{"token": "nope"})
		if resp.StatusCode == http.StatusTooManyRequests {
			got429 = true
		}
		_ = resp.Body.Close()
	}
	if !got429 {
		t.Fatalf("expected 429 rate limit to trigger")
	}
}
