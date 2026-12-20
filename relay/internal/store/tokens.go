package store

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"time"
)

type TokenRecord struct {
	TokenHash string    `json:"tokenHash"`
	PhoneID   string    `json:"phoneId"`
	CreatedAt time.Time `json:"createdAt"`
	Revoked   bool      `json:"revoked"`
}

var (
	ErrUnknownToken = errors.New("unknown token")
	ErrRevokedToken = errors.New("revoked token")
)

type TokenStore struct {
	mu      sync.RWMutex
	path    string
	records map[string]TokenRecord
}

func NewTokenStore(path string) (*TokenStore, error) {
	s := &TokenStore{
		path:    path,
		records: make(map[string]TokenRecord),
	}
	if err := s.load(); err != nil {
		return nil, err
	}
	return s, nil
}

func HashToken(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

func RandomHex(numBytes int) (string, error) {
	buf := make([]byte, numBytes)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	return hex.EncodeToString(buf), nil
}

func (s *TokenStore) Issue(phoneID string) (string, error) {
	token, err := RandomHex(32)
	if err != nil {
		return "", err
	}
	hash := HashToken(token)

	s.mu.Lock()
	defer s.mu.Unlock()
	s.records[hash] = TokenRecord{
		TokenHash: hash,
		PhoneID:   phoneID,
		CreatedAt: time.Now().UTC(),
		Revoked:   false,
	}
	if err := s.saveLocked(); err != nil {
		delete(s.records, hash)
		return "", err
	}
	return token, nil
}

func (s *TokenStore) Lookup(token string) (string, error) {
	if token == "" {
		return "", ErrUnknownToken
	}
	hash := HashToken(token)

	s.mu.RLock()
	rec, ok := s.records[hash]
	s.mu.RUnlock()
	if !ok {
		return "", ErrUnknownToken
	}
	if rec.Revoked {
		return "", ErrRevokedToken
	}
	return rec.PhoneID, nil
}

func (s *TokenStore) Revoke(token string) error {
	hash := HashToken(token)
	s.mu.Lock()
	defer s.mu.Unlock()
	rec, ok := s.records[hash]
	if !ok {
		return ErrUnknownToken
	}
	rec.Revoked = true
	s.records[hash] = rec
	return s.saveLocked()
}

func (s *TokenStore) load() error {
	if s.path == "" {
		return nil
	}
	data, err := os.ReadFile(s.path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	var list []TokenRecord
	if err := json.Unmarshal(data, &list); err != nil {
		return err
	}
	for _, r := range list {
		s.records[r.TokenHash] = r
	}
	return nil
}

func (s *TokenStore) saveLocked() error {
	if s.path == "" {
		return nil
	}
	dir := filepath.Dir(s.path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	list := make([]TokenRecord, 0, len(s.records))
	for _, r := range s.records {
		list = append(list, r)
	}
	data, err := json.MarshalIndent(list, "", "  ")
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".tokens-*.tmp")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpName)
		return err
	}
	if err := tmp.Chmod(0o600); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpName)
		return err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(tmpName)
		return err
	}
	return os.Rename(tmpName, s.path)
}
