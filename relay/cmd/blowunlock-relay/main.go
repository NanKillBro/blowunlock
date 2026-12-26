package main

import (
	"context"
	"log"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"syscall"
	"time"

	"blowunlock/relay/internal/relay"
	"blowunlock/relay/internal/store"
)

func main() {
	addr := envOr("BLOWUNLOCK_LISTEN", ":8080")
	adminSecret := os.Getenv("BLOWUNLOCK_ADMIN_SECRET")
	if len(adminSecret) < 24 {
		log.Fatal("BLOWUNLOCK_ADMIN_SECRET must be set and at least 24 characters long")
	}

	dataPath := envOr("BLOWUNLOCK_TOKENS_PATH", "/data/tokens.json")
	publicWSURL := os.Getenv("BLOWUNLOCK_PUBLIC_WS_URL")
	trustProxy := envOr("BLOWUNLOCK_TRUST_PROXY", "false") == "true"
	pingSec := envInt("BLOWUNLOCK_WS_PING_SECONDS", 60)
	phoneJoinSec := envInt("BLOWUNLOCK_PHONE_JOIN_TIMEOUT_SECONDS", 5)

	tokens, err := store.NewTokenStore(dataPath)
	if err != nil {
		log.Fatalf("load token store: %v", err)
	}

	srv := relay.NewServer(relay.Config{
		AdminSecret:      adminSecret,
		PublicWSURL:      publicWSURL,
		TrustProxy:       trustProxy,
		PingInterval:     time.Duration(pingSec) * time.Second,
		PhoneJoinTimeout: time.Duration(phoneJoinSec) * time.Second,
	}, tokens)

	bgCtx, bgCancel := context.WithCancel(context.Background())
	defer bgCancel()

	if fcmCreds := os.Getenv("BLOWUNLOCK_FCM_CREDENTIALS"); fcmCreds != "" {
		fcmTokensPath := envOr("BLOWUNLOCK_FCM_TOKENS_PATH", filepath.Join(filepath.Dir(dataPath), "fcm_tokens.json"))
		fcmStore, err := store.NewFCMStore(fcmTokensPath)
		if err != nil {
			log.Fatalf("load fcm token store: %v", err)
		}
		fcmDispatcher, err := relay.LoadFCMDispatcher(fcmCreds, fcmStore)
		if err != nil {
			log.Fatalf("load fcm credentials: %v", err)
		}
		fcmDispatcher.StartTokenRefresher(bgCtx)
		srv.SetFCM(fcmStore, fcmDispatcher)
		log.Printf("FCM wake enabled (project=%s)", fcmDispatcher.ProjectID())
	}

	httpSrv := &http.Server{
		Addr:              addr,
		Handler:           srv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
	}

	go func() {
		log.Printf("BlowUnlock relay listening on %s", addr)
		if err := httpSrv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Fatalf("listen: %v", err)
		}
	}()

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	<-sigCh

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = httpSrv.Shutdown(ctx)
}

func envOr(k, fallback string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return fallback
}

func envInt(k string, fallback int) int {
	v := os.Getenv(k)
	if v == "" {
		return fallback
	}
	n, err := strconv.Atoi(v)
	if err != nil || n <= 0 {
		return fallback
	}
	return n
}
