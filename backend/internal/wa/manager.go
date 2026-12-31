package wa

import (
	"context"
	"fmt"
	"log"
	"strings"
	"sync"
	"time"

	_ "github.com/mattn/go-sqlite3"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	waLog "go.mau.fi/whatsmeow/util/log"
	"google.golang.org/protobuf/proto"
)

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
	listeners map[chan OutgoingEvent]struct{}
	listMu    sync.RWMutex
}

func NewManager(dbDSN string) (*Manager, error) {
	dbLog := waLog.Stdout("WA-DB", "WARN", true)
	container, err := sqlstore.New("sqlite3", dbDSN, dbLog)
	if err != nil {
		return nil, err
	}
	deviceStore, err := container.GetFirstDevice()
	if err != nil {
		return nil, err
	}
	clientLog := waLog.Stdout("WA-Client", "INFO", true)
	client := whatsmeow.NewClient(deviceStore, clientLog)

	m := &Manager{
		client:    client,
		container: container,
		listeners: make(map[chan OutgoingEvent]struct{}),
	}
	client.AddEventHandler(m.handleWhatsAppEvent)
	return m, nil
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
		// Allow noise handshake & socket setup before invoking PairPhone
		time.Sleep(1500 * time.Millisecond)
	}

	code, err := m.client.PairPhone(ctx, digits, true, whatsmeow.PairClientChrome, "NEXUS Bot (Android)")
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
		return m.client.SetGroupAnnounce(groupJID, false)
	case "close":
		return m.client.SetGroupAnnounce(groupJID, true)
	case "setname":
		return m.client.SetGroupName(groupJID, value)
	case "setdesc":
		return m.client.SetGroupTopic(groupJID, "", "", value)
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
		_, err := m.client.UpdateGroupParticipants(groupJID, jids, waChange)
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
	now := v.Info.Timestamp.UnixMilli()
	// Check ProtocolMessage REVOKE (Anti-Delete)
	if pm := v.Message.GetProtocolMessage(); pm != nil && pm.GetType() == waE2E.ProtocolMessage_REVOKE {
		m.broadcast(OutgoingEvent{
			Type:      "revoke",
			MessageID: pm.GetKey().GetID(),
			ChatJID:   v.Info.Chat.String(),
			SenderJID: v.Info.Sender.String(),
			Timestamp: now,
		})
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
