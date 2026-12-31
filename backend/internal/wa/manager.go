package wa

import (
	"context"
	"database/sql"
	"fmt"
	"log"
	"strings"
	"sync"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	waLog "go.mau.fi/whatsmeow/util/log"
	"google.golang.org/protobuf/proto"
	_ "modernc.org/sqlite"
)

type BotConfig struct {
	BotEnabled              bool   `json:"botEnabled"`
	Prefix                  string `json:"prefix"`
	AllowSelfChatCommands   bool   `json:"allowSelfChatCommands"`
	AntiDeleteEnabled       bool   `json:"antiDeleteEnabled"`
	ViewOnceEnabled         bool   `json:"viewOnceEnabled"`
	AutoPeekViewOnce        bool   `json:"autoPeekViewOnce"`
	StickerEnabled          bool   `json:"stickerEnabled"`
	AutoSticker             bool   `json:"autoSticker"`
	DownloaderEnabled       bool   `json:"downloaderEnabled"`
	GroupEnabled            bool   `json:"groupEnabled"`
	AiEnabled               bool   `json:"aiEnabled"`
	StickerMaxDurationSec   int    `json:"stickerMaxDurationSec"`
	StickerTargetKb         int    `json:"stickerTargetKb"`
	StickerMaxKb            int    `json:"stickerMaxKb"`
	StickerMaxFps           int    `json:"stickerMaxFps"`
	StickerWebpQuality      int    `json:"stickerWebpQuality"`
	StickerIncludeAudioOpus bool   `json:"stickerIncludeAudioOpus"`
}

func DefaultBotConfig() BotConfig {
	return BotConfig{
		BotEnabled:            true,
		Prefix:                ".",
		AllowSelfChatCommands: true,
		AntiDeleteEnabled:     true,
		ViewOnceEnabled:       true,
		AutoPeekViewOnce:      true,
		StickerEnabled:        true,
		AutoSticker:           false,
		DownloaderEnabled:     true,
		GroupEnabled:          true,
		AiEnabled:             true,
		StickerMaxDurationSec: 8,
		StickerTargetKb:       850,
		StickerMaxKb:          1000,
		StickerMaxFps:         15,
		StickerWebpQuality:    72,
	}
}

type OutgoingEvent struct {
	Type           string `json:"type"`
	MessageID      string `json:"messageId,omitempty"`
	ChatJID        string `json:"chatJid,omitempty"`
	SenderJID      string `json:"senderJid,omitempty"`
	SenderName     string `json:"senderName,omitempty"`
	MessageType    string `json:"messageType,omitempty"`
	Text           string `json:"text,omitempty"`
	Caption        string `json:"caption,omitempty"`
	QuotedText     string `json:"quotedText,omitempty"`
	IsGroup        bool   `json:"isGroup,omitempty"`
	IsViewOnce     bool   `json:"isViewOnce,omitempty"`
	IsFromMe       bool   `json:"isFromMe,omitempty"`
	MediaSizeBytes int64  `json:"mediaSizeBytes,omitempty"`
	MediaAvailable bool   `json:"mediaAvailable,omitempty"`
	Status         string `json:"status,omitempty"`
	PairingCode    string `json:"pairingCode,omitempty"`
	JID            string `json:"jid,omitempty"`
	Reason         string `json:"reason,omitempty"`
	Timestamp      int64  `json:"timestamp"`
}

type Manager struct {
	client    *whatsmeow.Client
	container *sqlstore.Container
	mu        sync.RWMutex
	cfgMu     sync.RWMutex
	config    BotConfig
	listeners map[chan OutgoingEvent]struct{}
	listMu    sync.RWMutex
}

func NewManager(ctx context.Context, dbDSN string) (*Manager, error) {
	dbLog := waLog.Stdout("WA-DB", "WARN", true)

	db, err := sql.Open("sqlite", dbDSN)
	if err != nil {
		return nil, fmt.Errorf("open sqlite: %w", err)
	}
	// Single writer connection prevents SQLITE_BUSY under concurrent Android background access.
	db.SetMaxOpenConns(1)

	container := sqlstore.NewWithDB(db, "sqlite", dbLog)
	if err := container.Upgrade(ctx); err != nil {
		_ = container.Close()
		return nil, fmt.Errorf("upgrade sqlite schema: %w", err)
	}

	deviceStore, err := container.GetFirstDevice(ctx)
	if err != nil {
		_ = container.Close()
		return nil, fmt.Errorf("get first device: %w", err)
	}

	clientLog := waLog.Stdout("WA-Client", "INFO", true)
	client := whatsmeow.NewClient(deviceStore, clientLog)

	m := &Manager{
		client:    client,
		container: container,
		config:    DefaultBotConfig(),
		listeners: make(map[chan OutgoingEvent]struct{}),
	}
	client.AddEventHandler(m.handleWhatsAppEvent)
	return m, nil
}

func (m *Manager) UpdateConfig(cfg BotConfig) {
	m.cfgMu.Lock()
	defer m.cfgMu.Unlock()
	if strings.TrimSpace(cfg.Prefix) == "" {
		cfg.Prefix = "."
	}
	m.config = cfg
}

func (m *Manager) GetConfig() BotConfig {
	m.cfgMu.RLock()
	defer m.cfgMu.RUnlock()
	return m.config
}

func (m *Manager) HasExistingSession() bool {
	return m.client.Store.ID != nil
}

func (m *Manager) IsConnected() bool {
	return m.client.IsConnected() && m.client.Store.ID != nil
}

func (m *Manager) JIDString() string {
	if m.client.Store.ID == nil {
		return ""
	}
	return m.client.Store.ID.String()
}

func (m *Manager) ConnectOnly() error {
	if m.client.IsConnected() {
		return nil
	}
	return m.client.Connect()
}

// RequestPhonePairing connects the WhatsApp Multi-Device socket and calls real PairPhone.
// Phone must be digits only with country code (e.g., "6281234567890"), no '+' prefix.
func (m *Manager) RequestPhonePairing(ctx context.Context, phone string) (string, bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()

	if m.client.Store.ID != nil {
		if !m.client.IsConnected() {
			if err := m.client.Connect(); err != nil {
				return "", false, err
			}
		}
		return "", true, nil
	}

	digits := strings.Map(func(r rune) rune {
		if r >= '0' && r <= '9' {
			return r
		}
		return -1
	}, phone)
	if len(digits) < 8 || len(digits) > 15 {
		return "", false, fmt.Errorf("invalid phone number format")
	}

	if !m.client.IsConnected() {
		if err := m.client.Connect(); err != nil {
			return "", false, fmt.Errorf("socket connect failed: %w", err)
		}
		// Wait until websocket + noise handshake establishes connection before calling PairPhone
		deadline := time.Now().Add(8 * time.Second)
		for !m.client.IsConnected() && time.Now().Before(deadline) {
			time.Sleep(200 * time.Millisecond)
		}
		time.Sleep(1500 * time.Millisecond)
	}

	// WhatsApp strictly validates clientDisplayName as "Browser (OS)" from a whitelist.
	// Custom names like "NEXUS Bot (Android)" are rejected with 400 bad-request.
	log.Printf("Requesting PairPhone (digits_len=%d, client=Chrome (Linux))...", len(digits))
	code, err := m.client.PairPhone(ctx, digits, true, whatsmeow.PairClientChrome, "Chrome (Linux)")
	if err != nil {
		return "", false, fmt.Errorf("PairPhone failed: %w", err)
	}
	m.broadcast(OutgoingEvent{
		Type:        "pairing",
		PairingCode: code,
		Status:      "PAIRING",
		Timestamp:   time.Now().UnixMilli(),
	})
	return code, false, nil
}

func (m *Manager) Disconnect() {
	m.client.Disconnect()
	m.broadcast(OutgoingEvent{
		Type:      "disconnected",
		Status:    "DISCONNECTED",
		Reason:    "Manual disconnect",
		Timestamp: time.Now().UnixMilli(),
	})
}

func (m *Manager) SendText(ctx context.Context, chatJIDStr, text, quotedID string) error {
	jid, err := types.ParseJID(chatJIDStr)
	if err != nil {
		return err
	}
	msg := &waE2E.Message{
		Conversation: proto.String(text),
	}
	if quotedID != "" {
		msg = &waE2E.Message{
			ExtendedTextMessage: &waE2E.ExtendedTextMessage{
				Text: proto.String(text),
				ContextInfo: &waE2E.ContextInfo{
					StanzaID: proto.String(quotedID),
				},
			},
		}
	}
	_, err = m.client.SendMessage(ctx, jid, msg)
	return err
}

func (m *Manager) GroupAction(ctx context.Context, action, groupJIDStr string, targets []string, value string) error {
	groupJID, err := types.ParseJID(groupJIDStr)
	if err != nil {
		return err
	}
	switch action {
	case "open":
		return m.client.SetGroupAnnounce(ctx, groupJID, false)
	case "close":
		return m.client.SetGroupAnnounce(ctx, groupJID, true)
	case "setname":
		return m.client.SetGroupName(ctx, groupJID, value)
	case "setdesc":
		return m.client.SetGroupTopic(ctx, groupJID, "", "", value)
	case "kick", "add", "promote", "demote":
		var jids []types.JID
		for _, t := range targets {
			j, err := types.ParseJID(normalizeUserJID(t))
			if err != nil {
				continue
			}
			jids = append(jids, j)
		}
		if len(jids) == 0 {
			return fmt.Errorf("no valid target JIDs")
		}
		var waChange whatsmeow.ParticipantChange
		switch action {
		case "kick":
			waChange = whatsmeow.ParticipantChangeRemove
		case "add":
			waChange = whatsmeow.ParticipantChangeAdd
		case "promote":
			waChange = whatsmeow.ParticipantChangePromote
		case "demote":
			waChange = whatsmeow.ParticipantChangeDemote
		}
		_, err := m.client.UpdateGroupParticipants(ctx, groupJID, jids, waChange)
		return err
	default:
		return fmt.Errorf("unsupported group action: %s", action)
	}
}

func (m *Manager) Subscribe() chan OutgoingEvent {
	ch := make(chan OutgoingEvent, 128)
	m.listMu.Lock()
	m.listeners[ch] = struct{}{}
	m.listMu.Unlock()
	return ch
}

func (m *Manager) Unsubscribe(ch chan OutgoingEvent) {
	m.listMu.Lock()
	delete(m.listeners, ch)
	m.listMu.Unlock()
	close(ch)
}

func (m *Manager) broadcast(evt OutgoingEvent) {
	m.listMu.RLock()
	defer m.listMu.RUnlock()
	for ch := range m.listeners {
		select {
		case ch <- evt:
		default:
			// Drop oldest backpressure safeguard without deadlocking socket reader
		}
	}
}

func (m *Manager) handleWhatsAppEvent(raw interface{}) {
	now := time.Now().UnixMilli()
	switch v := raw.(type) {
	case *events.PairSuccess:
		log.Printf("PairSuccess: %s", v.ID.String())
		m.broadcast(OutgoingEvent{Type: "pair_success", Status: "CONNECTED", JID: v.ID.String(), Timestamp: now})
	case *events.Connected:
		m.broadcast(OutgoingEvent{Type: "connected", Status: "CONNECTED", JID: m.JIDString(), Timestamp: now})
	case *events.Disconnected:
		m.broadcast(OutgoingEvent{Type: "disconnected", Status: "DISCONNECTED", Reason: "Socket closed", Timestamp: now})
	case *events.Message:
		m.dispatchMessageEvent(v)
	}
}

func (m *Manager) dispatchMessageEvent(v *events.Message) {
	if v.Message == nil {
		return
	}
	cfg := m.GetConfig()
	now := v.Info.Timestamp.UnixMilli()

	// Check ProtocolMessage REVOKE (Anti-Delete)
	if pm := v.Message.GetProtocolMessage(); pm != nil && pm.GetType() == waE2E.ProtocolMessage_REVOKE {
		if !cfg.AntiDeleteEnabled {
			return
		}
		m.broadcast(OutgoingEvent{
			Type:      "revoke",
			MessageID: pm.GetKey().GetID(),
			ChatJID:   v.Info.Chat.String(),
			SenderJID: v.Info.Sender.String(),
			IsFromMe:  v.Info.IsFromMe,
			Timestamp: now,
		})
		return
	}

	// Filter self-chat / own messages when AllowSelfChatCommands is explicitly disabled
	if v.Info.IsFromMe && !cfg.AllowSelfChatCommands {
		return
	}

	isViewOnce := v.IsViewOnce || v.Message.GetViewOnceMessage() != nil || v.Message.GetViewOnceMessageV2() != nil
	msgType := "TEXT"
	text := v.Message.GetConversation()
	caption := ""
	var mediaSize int64
	mediaAvail := false

	if ext := v.Message.GetExtendedTextMessage(); ext != nil && text == "" {
		text = ext.GetText()
	}
	if img := v.Message.GetImageMessage(); img != nil {
		msgType = "IMAGE"
		caption = img.GetCaption()
		mediaSize = int64(img.GetFileLength())
		mediaAvail = img.GetURL() != ""
	} else if vid := v.Message.GetVideoMessage(); vid != nil {
		msgType = "VIDEO"
		caption = vid.GetCaption()
		mediaSize = int64(vid.GetFileLength())
		mediaAvail = vid.GetURL() != ""
	} else if aud := v.Message.GetAudioMessage(); aud != nil {
		msgType = "AUDIO"
		mediaSize = int64(aud.GetFileLength())
		mediaAvail = aud.GetURL() != ""
	} else if stk := v.Message.GetStickerMessage(); stk != nil {
		msgType = "STICKER"
		mediaSize = int64(stk.GetFileLength())
		mediaAvail = stk.GetURL() != ""
	} else if doc := v.Message.GetDocumentMessage(); doc != nil {
		msgType = "DOCUMENT"
		caption = doc.GetCaption()
		mediaSize = int64(doc.GetFileLength())
		mediaAvail = doc.GetURL() != ""
	}

	evtType := "message"
	if isViewOnce {
		if !cfg.ViewOnceEnabled {
			return
		}
		evtType = "view_once"
	}

	m.broadcast(OutgoingEvent{
		Type:           evtType,
		MessageID:      v.Info.ID,
		ChatJID:        v.Info.Chat.String(),
		SenderJID:      v.Info.Sender.String(),
		SenderName:     v.Info.PushName,
		MessageType:    msgType,
		Text:           text,
		Caption:        caption,
		IsGroup:        v.Info.IsGroup,
		IsViewOnce:     isViewOnce,
		IsFromMe:       v.Info.IsFromMe,
		MediaSizeBytes: mediaSize,
		MediaAvailable: mediaAvail,
		Timestamp:      now,
	})
}

func normalizeUserJID(raw string) string {
	raw = strings.TrimSpace(strings.TrimPrefix(raw, "@"))
	if strings.Contains(raw, "@") {
		return raw
	}
	return raw + "@s.whatsapp.net"
}

func (m *Manager) Close() {
	m.client.Disconnect()
	_ = m.container.Close()
}
