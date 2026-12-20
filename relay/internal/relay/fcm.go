package relay

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"

	"blowunlock/relay/internal/store"
)

const (
	defaultFCMTokenURI = "https://oauth2.googleapis.com/token"
	defaultFCMAPIBase  = "https://fcm.googleapis.com"
	fcmScope           = "https://www.googleapis.com/auth/firebase.messaging"
)

type ServiceAccount struct {
	ProjectID   string `json:"project_id"`
	ClientEmail string `json:"client_email"`
	PrivateKey  string `json:"private_key"`
	TokenURI    string `json:"token_uri"`
}

type FCMWakeDispatcher struct {
	sa         ServiceAccount
	privateKey *rsa.PrivateKey
	store      *store.FCMStore
	httpClient *http.Client
	apiBase    string

	tokMu     sync.Mutex
	tokValue  string
	tokExpiry time.Time
}

func LoadFCMDispatcher(credPath string, fcmStore *store.FCMStore) (*FCMWakeDispatcher, error) {
	raw, err := os.ReadFile(credPath)
	if err != nil {
		return nil, fmt.Errorf("read fcm credentials: %w", err)
	}
	return NewFCMDispatcherFromJSON(raw, fcmStore, "", nil)
}

func NewFCMDispatcherFromJSON(raw []byte, fcmStore *store.FCMStore, apiBase string, client *http.Client) (*FCMWakeDispatcher, error) {
	var sa ServiceAccount
	if err := json.Unmarshal(raw, &sa); err != nil {
		return nil, fmt.Errorf("parse service account json: %w", err)
	}
	if sa.ProjectID == "" || sa.ClientEmail == "" || sa.PrivateKey == "" {
		return nil, errors.New("service account json missing project_id, client_email, or private_key")
	}
	if sa.TokenURI == "" {
		sa.TokenURI = defaultFCMTokenURI
	}
	key, err := parseRSAPrivateKey(sa.PrivateKey)
	if err != nil {
		return nil, err
	}
	if apiBase == "" {
		apiBase = defaultFCMAPIBase
	}
	if client == nil {
		client = &http.Client{Timeout: 8 * time.Second}
	}
	return &FCMWakeDispatcher{
		sa:         sa,
		privateKey: key,
		store:      fcmStore,
		httpClient: client,
		apiBase:    strings.TrimRight(apiBase, "/"),
	}, nil
}

func (f *FCMWakeDispatcher) ProjectID() string {
	return f.sa.ProjectID
}

func (f *FCMWakeDispatcher) Wake(phoneID string, payload WakePayload) error {
	fcmToken, ok := f.store.Lookup(phoneID)
	if !ok {
		return ErrPhoneOffline
	}
	accessToken, err := f.getAccessToken(context.Background())
	if err != nil {
		return fmt.Errorf("fcm auth: %w", err)
	}

	// Omit relayUrl so Google never sees the private VPS URL/prefix; Android uses its configured VPS URL.
	msg := map[string]any{
		"message": map[string]any{
			"token": fcmToken,
			"data": map[string]string{
				"type":      payload.Type,
				"sessionId": payload.SessionID,
				"joinToken": payload.JoinToken,
			},
			"android": map[string]any{
				"priority": "HIGH",
				"ttl":      "60s",
			},
		},
	}
	body, err := json.Marshal(msg)
	if err != nil {
		return err
	}

	endpoint := fmt.Sprintf("%s/v1/projects/%s/messages:send", f.apiBase, url.PathEscape(f.sa.ProjectID))
	req, err := http.NewRequestWithContext(context.Background(), http.MethodPost, endpoint, bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+accessToken)
	req.Header.Set("Content-Type", "application/json")

	resp, err := f.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	respBody, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
	if resp.StatusCode >= 200 && resp.StatusCode < 300 {
		return nil
	}
	if resp.StatusCode == http.StatusNotFound || strings.Contains(string(respBody), "UNREGISTERED") {
		f.store.RemoveIfMatches(phoneID, fcmToken)
		return ErrPhoneOffline
	}
	return fmt.Errorf("fcm send failed (HTTP %d)", resp.StatusCode)
}

func (f *FCMWakeDispatcher) getAccessToken(ctx context.Context) (string, error) {
	f.tokMu.Lock()
	defer f.tokMu.Unlock()

	if f.tokValue != "" && time.Now().Add(5*time.Minute).Before(f.tokExpiry) {
		return f.tokValue, nil
	}

	assertion, err := f.signJWT()
	if err != nil {
		return "", err
	}
	form := url.Values{
		"grant_type": {"urn:ietf:params:oauth:grant-type:jwt-bearer"},
		"assertion":  {assertion},
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, f.sa.TokenURI, strings.NewReader(form.Encode()))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")

	resp, err := f.httpClient.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("oauth token exchange failed (HTTP %d)", resp.StatusCode)
	}
	var out struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int    `json:"expires_in"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 8192)).Decode(&out); err != nil {
		return "", err
	}
	if out.AccessToken == "" {
		return "", errors.New("empty access_token in oauth response")
	}
	ttl := time.Duration(out.ExpiresIn) * time.Second
	if ttl <= 0 {
		ttl = time.Hour
	}
	f.tokValue = out.AccessToken
	f.tokExpiry = time.Now().Add(ttl)
	return f.tokValue, nil
}

func (f *FCMWakeDispatcher) signJWT() (string, error) {
	now := time.Now().Unix()
	headerJSON := `{"alg":"RS256","typ":"JWT"}`
	claims, err := json.Marshal(map[string]any{
		"iss":   f.sa.ClientEmail,
		"scope": fcmScope,
		"aud":   f.sa.TokenURI,
		"iat":   now,
		"exp":   now + 3600,
	})
	if err != nil {
		return "", err
	}
	unsigned := base64.RawURLEncoding.EncodeToString([]byte(headerJSON)) + "." +
		base64.RawURLEncoding.EncodeToString(claims)

	sum := sha256.Sum256([]byte(unsigned))
	sig, err := rsa.SignPKCS1v15(rand.Reader, f.privateKey, crypto.SHA256, sum[:])
	if err != nil {
		return "", err
	}
	return unsigned + "." + base64.RawURLEncoding.EncodeToString(sig), nil
}

func parseRSAPrivateKey(pemStr string) (*rsa.PrivateKey, error) {
	block, _ := pem.Decode([]byte(pemStr))
	if block == nil {
		return nil, errors.New("invalid private_key PEM")
	}
	if k, err := x509.ParsePKCS8PrivateKey(block.Bytes); err == nil {
		rsaKey, ok := k.(*rsa.PrivateKey)
		if !ok {
			return nil, errors.New("service account key is not RSA")
		}
		return rsaKey, nil
	}
	if k, err := x509.ParsePKCS1PrivateKey(block.Bytes); err == nil {
		return k, nil
	}
	return nil, errors.New("unsupported RSA private_key format")
}

type HybridWakeDispatcher struct {
	ws  *WSWakeHub
	fcm WakeDispatcher
}

func NewHybridWakeDispatcher(ws *WSWakeHub, fcm WakeDispatcher) *HybridWakeDispatcher {
	return &HybridWakeDispatcher{ws: ws, fcm: fcm}
}

func (h *HybridWakeDispatcher) Wake(phoneID string, payload WakePayload) error {
	if h.ws != nil && h.ws.IsOnline(phoneID) {
		if err := h.ws.Wake(phoneID, payload); err == nil {
			return nil
		}
	}
	if h.fcm != nil {
		return h.fcm.Wake(phoneID, payload)
	}
	return ErrPhoneOffline
}
