package main

import (
	"context"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"nexus-wa-backend/internal/api"
	"nexus-wa-backend/internal/wa"
)

func main() {
	addr := getenv("NEXUS_BIND_ADDR", "127.0.0.1:8765")
	dbPath := getenv("NEXUS_SESSION_DB", "file:nexus_session.db?_foreign_keys=on")
	authToken := os.Getenv("NEXUS_API_TOKEN")

	manager, err := wa.NewManager(dbPath)
	if err != nil {
		log.Fatalf("Failed to initialize whatsmeow manager: %v", err)
	}
	defer manager.Close()

	// Restore existing WhatsApp session automatically if already paired
	if manager.HasExistingSession() {
		log.Println("Existing WhatsApp session found; reconnecting...")
		if err := manager.ConnectOnly(); err != nil {
			log.Printf("Auto-reconnect warning: %v", err)
		}
	}

	server := api.NewServer(manager, authToken)
	httpServer := &http.Server{
		Addr:              addr,
		Handler:           server.Routes(),
		ReadHeaderTimeout: 10 * time.Second,
	}

	go func() {
		log.Printf("NEXUS WhatsApp Backend listening on http://%s", addr)
		if authToken == "" {
			log.Println("WARN: NEXUS_API_TOKEN is empty; bind strictly to 127.0.0.1 for local Termux use.")
		}
		if err := httpServer.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Fatalf("HTTP server error: %v", err)
		}
	}()

	sig := make(chan os.Signal, 1)
	signal.Notify(sig, os.Interrupt, syscall.SIGTERM)
	<-sig

	log.Println("Graceful shutdown initiated...")
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	_ = httpServer.Shutdown(ctx)
	manager.Disconnect()
}

func getenv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}
