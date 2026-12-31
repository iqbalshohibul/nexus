package wa

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"sort"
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
	AntiDeletePrivate       bool   `json:"antiDeletePrivate"`
	AntiDeleteGroup         bool   `json:"antiDeleteGroup"`
	AntiDeleteSaveMedia     bool   `json:"antiDeleteSaveMedia"`
	AntiDeleteTargetJid     string `json:"antiDeleteTargetJid"`
	ViewOnceEnabled         bool   `json:"viewOnceEnabled"`
	AutoPeekViewOnce        bool   `json:"autoPeekViewOnce"`
	ViewOnceNotify          bool   `json:"viewOnceNotify"`
	ViewOnceSaveMedia       bool   `json:"viewOnceSaveMedia"`
	ViewOnceMaxSizeMb       int    `json:"viewOnceMaxSizeMb"`
	ViewOnceTargetJid       string `json:"viewOnceTargetJid"`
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
		AntiDeletePrivate:     true,
		AntiDeleteGroup:       true,
		AntiDeleteSaveMedia:   true,
		ViewOnceEnabled:       true,
		AutoPeekViewOnce:      true,
		ViewOnceNotify:        true,
		ViewOnceSaveMedia:     true,
		ViewOnceMaxSizeMb:     15,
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
	Type              string `json:"type"`
	MessageID         string `json:"messageId,omitempty"`
	ChatJID           string `json:"chatJid,omitempty"`
	SenderJID         string `json:"senderJid,omitempty"`
	SenderName        string `json:"senderName,omitempty"`
	MessageType       string `json:"messageType,omitempty"`
	Text              string `json:"text,omitempty"`
	Caption           string `json:"caption,omitempty"`
	QuotedText        string `json:"quotedText,omitempty"`
	QuotedMessageID   string `json:"quotedMessageId,omitempty"`
	QuotedMessageType string `json:"quotedMessageType,omitempty"`
	QuotedMediaID     string `json:"quotedMediaId,omitempty"`
	QuotedMimeType    string `json:"quotedMimeType,omitempty"`
	MediaID           string `json:"mediaId,omitempty"`
	MimeType          string `json:"mimeType,omitempty"`
	IsGroup           bool   `json:"isGroup,omitempty"`
	IsViewOnce        bool   `json:"isViewOnce,omitempty"`
	IsFromMe          bool   `json:"isFromMe,omitempty"`
	AlreadyForwarded  bool   `json:"alreadyForwarded,omitempty"`
	MediaSizeBytes    int64  `json:"mediaSizeBytes,omitempty"`
	MediaAvailable    bool   `json:"mediaAvailable,omitempty"`
	Status            string `json:"status,omitempty"`
	PairingCode       string `json:"pairingCode,omitempty"`
	JID               string `json:"jid,omitempty"`
	SelfJID           string `json:"selfJid,omitempty"`
	Reason            string `json:"reason,omitempty"`
	Timestamp         int64  `json:"timestamp"`
}

type cachedMessage struct {
	MessageID   string
	ChatJID     string
	SenderJID   string
	SenderName  string
	MessageType string
	Text        string
	Caption     string
	IsGroup     bool
	MediaID     string
	MimeType    string
	FileName    string
	SizeBytes   int64
	Timestamp   int64
}

type cachedMedia struct {
	Path     string
	MimeType string
	FileName string
	Size     int64
	AddedAt  time.Time
}

const (
	maxCachedMessages   = 300
	maxMediaCacheBytes  = 64 * 1024 * 1024 // 64 MiB soft cap on cached media
	maxAntiDeleteSize   = 12 * 1024 * 1024 // 12 MiB cap per cached regular message
	maxStickerInputSize = 15 * 1024 * 1024 // 15 MiB cap for sticker source media
)

type Manager struct {
	client    *whatsmeow.Client
	container *sqlstore.Container
	mu        sync.RWMutex
	cfgMu     sync.RWMutex
	config    BotConfig
	listeners map[chan OutgoingEvent]struct{}
	listMu    sync.RWMutex

	cacheDir     string
	cacheMu      sync.Mutex
	msgCache     map[string]cachedMessage
	msgOrder     []string
	mediaCache   map[string]cachedMedia
	totalMediaSz int64
}

func NewManager(ctx context.Context, dbDSN string, tempDir string) (*Manager, error) {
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

	cacheDir := filepath.Join(tempDir, "wa_cache")
	_ = os.MkdirAll(cacheDir, 0o755)

	m := &Manager{
		client:     client,
		container:  container,
		config:     DefaultBotConfig(),
		listeners:  make(map[chan OutgoingEvent]struct{}),
		cacheDir:   cacheDir,
		msgCache:   make(map[string]cachedMessage, 64),
		mediaCache: make(map[string]cachedMedia, 32),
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
	if cfg.ViewOnceMaxSizeMb <= 0 {
		cfg.ViewOnceMaxSizeMb = 15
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

func (m *Manager) SelfJIDString() string {
	if m.client.Store.ID == nil {
		return ""
	}
	return m.client.Store.ID.ToNonAD().String()
}

func (m *Manager) resolveTargetJID(raw string) (types.JID, error) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" || strings.EqualFold(trimmed, "self") {
		if m.client.Store.ID == nil {
			return types.EmptyJID, fmt.Errorf("WhatsApp belum terhubung")
		}
		return m.client.Store.ID.ToNonAD(), nil
	}
	normalized := normalizeUserJID(trimmed)
	parsed, err := types.ParseJID(normalized)
	if err != nil {
		return types.EmptyJID, err
	}
	if parsed.Server == types.DefaultUserServer {
		return parsed.ToNonAD(), nil
	}
	return parsed, nil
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
		deadline := time.Now().Add(8 * time.Second)
		for !m.client.IsConnected() && time.Now().Before(deadline) {
			time.Sleep(200 * time.Millisecond)
		}
		time.Sleep(1500 * time.Millisecond)
	}

	// WhatsApp strictly validates clientDisplayName as "Browser (OS)" from a whitelist.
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
	jid, err := m.resolveTargetJID(chatJIDStr)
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

func (m *Manager) SendSticker(ctx context.Context, chatJIDStr string, webpData []byte, isAnimated bool, quotedID string) error {
	if len(webpData) == 0 {
		return fmt.Errorf("data sticker WebP kosong")
	}
	jid, err := m.resolveTargetJID(chatJIDStr)
	if err != nil {
		return err
	}
	uploadResp, err := m.client.Upload(ctx, webpData, whatsmeow.MediaImage)
	if err != nil {
		return fmt.Errorf("upload sticker gagal: %w", err)
	}
	var ctxInfo *waE2E.ContextInfo
	if quotedID != "" {
		ctxInfo = &waE2E.ContextInfo{
			StanzaID: proto.String(quotedID),
		}
	}
	msg := &waE2E.Message{
		StickerMessage: &waE2E.StickerMessage{
			URL:           proto.String(uploadResp.URL),
			DirectPath:    proto.String(uploadResp.DirectPath),
			MediaKey:      uploadResp.MediaKey,
			Mimetype:      proto.String("image/webp"),
			FileEncSHA256: uploadResp.FileEncSHA256,
			FileSHA256:    uploadResp.FileSHA256,
			FileLength:    proto.Uint64(uploadResp.FileLength),
			Width:         proto.Uint32(512),
			Height:        proto.Uint32(512),
			IsAnimated:    proto.Bool(isAnimated),
			ContextInfo:   ctxInfo,
		},
	}
	_, err = m.client.SendMessage(ctx, jid, msg)
	return err
}

func (m *Manager) SendMedia(ctx context.Context, chatJIDStr string, data []byte, mimeType, caption, fileName, quotedID string) error {
	if len(data) == 0 {
		return fmt.Errorf("data media kosong")
	}
	jid, err := m.resolveTargetJID(chatJIDStr)
	if err != nil {
		return err
	}
	lowerMime := strings.ToLower(strings.TrimSpace(mimeType))
	if lowerMime == "" {
		lowerMime = "application/octet-stream"
	}

	var ctxInfo *waE2E.ContextInfo
	if quotedID != "" {
		ctxInfo = &waE2E.ContextInfo{
			StanzaID: proto.String(quotedID),
		}
	}

	var msg *waE2E.Message
	switch {
	case strings.HasPrefix(lowerMime, "image/webp") && strings.Contains(strings.ToLower(fileName), "sticker"):
		return m.SendSticker(ctx, jid.String(), data, false, quotedID)
	case strings.HasPrefix(lowerMime, "image/"):
		up, err := m.client.Upload(ctx, data, whatsmeow.MediaImage)
		if err != nil {
			return fmt.Errorf("upload image gagal: %w", err)
		}
		msg = &waE2E.Message{
			ImageMessage: &waE2E.ImageMessage{
				URL:           proto.String(up.URL),
				DirectPath:    proto.String(up.DirectPath),
				MediaKey:      up.MediaKey,
				Mimetype:      proto.String(lowerMime),
				Caption:       proto.String(caption),
				FileEncSHA256: up.FileEncSHA256,
				FileSHA256:    up.FileSHA256,
				FileLength:    proto.Uint64(up.FileLength),
				ContextInfo:   ctxInfo,
			},
		}
	case strings.HasPrefix(lowerMime, "video/"):
		up, err := m.client.Upload(ctx, data, whatsmeow.MediaVideo)
		if err != nil {
			return fmt.Errorf("upload video gagal: %w", err)
		}
		msg = &waE2E.Message{
			VideoMessage: &waE2E.VideoMessage{
				URL:           proto.String(up.URL),
				DirectPath:    proto.String(up.DirectPath),
				MediaKey:      up.MediaKey,
				Mimetype:      proto.String(lowerMime),
				Caption:       proto.String(caption),
				FileEncSHA256: up.FileEncSHA256,
				FileSHA256:    up.FileSHA256,
				FileLength:    proto.Uint64(up.FileLength),
				ContextInfo:   ctxInfo,
			},
		}
	case strings.HasPrefix(lowerMime, "audio/"):
		up, err := m.client.Upload(ctx, data, whatsmeow.MediaAudio)
		if err != nil {
			return fmt.Errorf("upload audio gagal: %w", err)
		}
		ptt := strings.Contains(lowerMime, "ogg") || strings.Contains(lowerMime, "opus")
		msg = &waE2E.Message{
			AudioMessage: &waE2E.AudioMessage{
				URL:           proto.String(up.URL),
				DirectPath:    proto.String(up.DirectPath),
				MediaKey:      up.MediaKey,
				Mimetype:      proto.String(lowerMime),
				FileEncSHA256: up.FileEncSHA256,
				FileSHA256:    up.FileSHA256,
				FileLength:    proto.Uint64(up.FileLength),
				PTT:           proto.Bool(ptt),
				ContextInfo:   ctxInfo,
			},
		}
	default:
		up, err := m.client.Upload(ctx, data, whatsmeow.MediaDocument)
		if err != nil {
			return fmt.Errorf("upload document gagal: %w", err)
		}
		if fileName == "" {
			fileName = "media_nexus"
		}
		msg = &waE2E.Message{
			DocumentMessage: &waE2E.DocumentMessage{
				URL:           proto.String(up.URL),
				DirectPath:    proto.String(up.DirectPath),
				MediaKey:      up.MediaKey,
				Mimetype:      proto.String(lowerMime),
				Title:         proto.String(fileName),
				FileName:      proto.String(fileName),
				Caption:       proto.String(caption),
				FileEncSHA256: up.FileEncSHA256,
				FileSHA256:    up.FileSHA256,
				FileLength:    proto.Uint64(up.FileLength),
				ContextInfo:   ctxInfo,
			},
		}
	}

	_, err = m.client.SendMessage(ctx, jid, msg)
	return err
}

func (m *Manager) GetCachedMedia(mediaID string) (path string, mimeType string, fileName string, ok bool) {
	if !isSafeMediaID(mediaID) {
		return "", "", "", false
	}
	m.cacheMu.Lock()
	entry, exists := m.mediaCache[mediaID]
	m.cacheMu.Unlock()
	if !exists {
		return "", "", "", false
	}
	if _, err := os.Stat(entry.Path); err != nil {
		return "", "", "", false
	}
	return entry.Path, entry.MimeType, entry.FileName, true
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
		m.broadcast(OutgoingEvent{Type: "pair_success", Status: "CONNECTED", JID: v.ID.String(), SelfJID: v.ID.ToNonAD().String(), Timestamp: now})
	case *events.Connected:
		m.broadcast(OutgoingEvent{Type: "connected", Status: "CONNECTED", JID: m.JIDString(), SelfJID: m.SelfJIDString(), Timestamp: now})
	case *events.Disconnected:
		m.broadcast(OutgoingEvent{Type: "disconnected", Status: "DISCONNECTED", Reason: "Socket closed", Timestamp: now})
	case *events.Message:
		m.dispatchMessageEvent(v)
	}
}

type extractedMedia struct {
	msgType      string
	caption      string
	mimeType     string
	fileName     string
	sizeBytes    int64
	downloadable whatsmeow.DownloadableMessage
	ctxInfo      *waE2E.ContextInfo
	text         string
}

func unwrapMessage(root *waE2E.Message) (*waE2E.Message, bool) {
	cur := root
	isVO := false
	for i := 0; i < 6 && cur != nil; i++ {
		if vo := cur.GetViewOnceMessage(); vo != nil && vo.GetMessage() != nil {
			isVO = true
			cur = vo.GetMessage()
			continue
		}
		if vo2 := cur.GetViewOnceMessageV2(); vo2 != nil && vo2.GetMessage() != nil {
			isVO = true
			cur = vo2.GetMessage()
			continue
		}
		if vo2e := cur.GetViewOnceMessageV2Extension(); vo2e != nil && vo2e.GetMessage() != nil {
			isVO = true
			cur = vo2e.GetMessage()
			continue
		}
		if eph := cur.GetEphemeralMessage(); eph != nil && eph.GetMessage() != nil {
			cur = eph.GetMessage()
			continue
		}
		if dwc := cur.GetDocumentWithCaptionMessage(); dwc != nil && dwc.GetMessage() != nil {
			cur = dwc.GetMessage()
			continue
		}
		break
	}
	return cur, isVO
}

func extractMessageDetails(msg *waE2E.Message) extractedMedia {
	res := extractedMedia{msgType: "TEXT"}
	if msg == nil {
		return res
	}
	if txt := msg.GetConversation(); txt != "" {
		res.text = txt
	}
	if ext := msg.GetExtendedTextMessage(); ext != nil {
		if res.text == "" {
			res.text = ext.GetText()
		}
		res.ctxInfo = ext.GetContextInfo()
	}
	switch {
	case msg.GetImageMessage() != nil:
		img := msg.GetImageMessage()
		res.msgType = "IMAGE"
		res.caption = img.GetCaption()
		res.mimeType = img.GetMimetype()
		if res.mimeType == "" {
			res.mimeType = "image/jpeg"
		}
		res.sizeBytes = int64(img.GetFileLength())
		res.ctxInfo = img.GetContextInfo()
		if img.GetURL() != "" || img.GetDirectPath() != "" {
			res.downloadable = img
		}
	case msg.GetVideoMessage() != nil:
		vid := msg.GetVideoMessage()
		res.msgType = "VIDEO"
		res.caption = vid.GetCaption()
		res.mimeType = vid.GetMimetype()
		if res.mimeType == "" {
			res.mimeType = "video/mp4"
		}
		res.sizeBytes = int64(vid.GetFileLength())
		res.ctxInfo = vid.GetContextInfo()
		if vid.GetURL() != "" || vid.GetDirectPath() != "" {
			res.downloadable = vid
		}
	case msg.GetAudioMessage() != nil:
		aud := msg.GetAudioMessage()
		res.msgType = "AUDIO"
		res.mimeType = aud.GetMimetype()
		if res.mimeType == "" {
			res.mimeType = "audio/ogg; codecs=opus"
		}
		res.sizeBytes = int64(aud.GetFileLength())
		res.ctxInfo = aud.GetContextInfo()
		if aud.GetURL() != "" || aud.GetDirectPath() != "" {
			res.downloadable = aud
		}
	case msg.GetStickerMessage() != nil:
		stk := msg.GetStickerMessage()
		res.msgType = "STICKER"
		res.mimeType = stk.GetMimetype()
		if res.mimeType == "" {
			res.mimeType = "image/webp"
		}
		res.sizeBytes = int64(stk.GetFileLength())
		res.ctxInfo = stk.GetContextInfo()
		if stk.GetURL() != "" || stk.GetDirectPath() != "" {
			res.downloadable = stk
		}
	case msg.GetDocumentMessage() != nil:
		doc := msg.GetDocumentMessage()
		res.msgType = "DOCUMENT"
		res.caption = doc.GetCaption()
		res.fileName = doc.GetFileName()
		res.mimeType = doc.GetMimetype()
		if res.mimeType == "" {
			res.mimeType = "application/octet-stream"
		}
		res.sizeBytes = int64(doc.GetFileLength())
		res.ctxInfo = doc.GetContextInfo()
		if doc.GetURL() != "" || doc.GetDirectPath() != "" {
			res.downloadable = doc
		}
	}
	return res
}

func (m *Manager) dispatchMessageEvent(v *events.Message) {
	if v.Message == nil {
		return
	}
	cfg := m.GetConfig()
	now := v.Info.Timestamp.UnixMilli()

	innerMsg, unwrappedVO := unwrapMessage(v.Message)
	isViewOnce := v.IsViewOnce || unwrappedVO

	// Check ProtocolMessage REVOKE (Anti-Delete)
	if pm := innerMsg.GetProtocolMessage(); pm != nil && pm.GetType() == waE2E.ProtocolMessage_REVOKE {
		if !cfg.AntiDeleteEnabled {
			return
		}
		revokedID := pm.GetKey().GetID()
		go m.handleRevoke(cfg, v, revokedID, now)
		return
	}

	details := extractMessageDetails(innerMsg)
	senderName := strings.TrimSpace(v.Info.PushName)
	if senderName == "" {
		senderName = v.Info.Sender.User
	}

	// Always handle incoming ViewOnce (even if AllowSelfChatCommands is off)
	if isViewOnce && cfg.ViewOnceEnabled {
		go m.handleViewOnce(cfg, v, details, senderName, now)
		return
	}

	// Filter self-chat / own messages when AllowSelfChatCommands is explicitly disabled
	if v.Info.IsFromMe && !cfg.AllowSelfChatCommands {
		return
	}

	// Check if this message has a quoted message (for .s / .sticker / .toimg / .peek replies)
	var quotedID, quotedText, quotedType, quotedMediaID, quotedMime string
	if details.ctxInfo != nil && details.ctxInfo.GetQuotedMessage() != nil {
		quotedID = details.ctxInfo.GetStanzaID()
		qInner, _ := unwrapMessage(details.ctxInfo.GetQuotedMessage())
		qDetails := extractMessageDetails(qInner)
		quotedType = qDetails.msgType
		quotedText = strings.TrimSpace(qDetails.text)
		if quotedText == "" {
			quotedText = strings.TrimSpace(qDetails.caption)
		}
		quotedMime = qDetails.mimeType

		// Download quoted media if message is a command or sticker/media command
		cmdText := strings.TrimSpace(details.text)
		if cmdText == "" {
			cmdText = strings.TrimSpace(details.caption)
		}
		if strings.HasPrefix(cmdText, cfg.Prefix) && qDetails.downloadable != nil && qDetails.sizeBytes <= maxStickerInputSize {
			if id, _, err := m.downloadAndCache(qDetails.downloadable, qDetails.mimeType, qDetails.fileName); err == nil {
				quotedMediaID = id
			} else {
				log.Printf("WARN: download quoted media failed: %v", err)
			}
		} else if quotedID != "" {
			if cm, ok := m.getCachedMessage(quotedID); ok && cm.MediaID != "" {
				quotedMediaID = cm.MediaID
				if quotedMime == "" {
					quotedMime = cm.MimeType
				}
			}
		}
	}

	// Download attached media if needed for:
	// (a) Anti-Delete recovery cache (incoming non-self messages)
	// (b) Command with media caption (.s / .sticker / .circle / .scrop / .meme)
	var mediaID string
	cmdText := strings.TrimSpace(details.text)
	if cmdText == "" {
		cmdText = strings.TrimSpace(details.caption)
	}
	isCmdWithMedia := strings.HasPrefix(cmdText, cfg.Prefix) && details.downloadable != nil
	shouldCacheAntiDelete := cfg.AntiDeleteEnabled && cfg.AntiDeleteSaveMedia && !v.Info.IsFromMe &&
		((v.Info.IsGroup && cfg.AntiDeleteGroup) || (!v.Info.IsGroup && cfg.AntiDeletePrivate)) &&
		details.downloadable != nil && details.sizeBytes > 0 && details.sizeBytes <= maxAntiDeleteSize

	if (isCmdWithMedia && details.sizeBytes <= maxStickerInputSize) || shouldCacheAntiDelete {
		if id, _, err := m.downloadAndCache(details.downloadable, details.mimeType, details.fileName); err == nil {
			mediaID = id
		} else {
			log.Printf("WARN: cache incoming media failed (%s): %v", details.msgType, err)
		}
	}

	// Record incoming non-self message in memory cache for reliable Anti-Delete recovery
	if !v.Info.IsFromMe && v.Info.ID != "" && cfg.AntiDeleteEnabled {
		m.putCachedMessage(cachedMessage{
			MessageID:   v.Info.ID,
			ChatJID:     v.Info.Chat.String(),
			SenderJID:   v.Info.Sender.String(),
			SenderName:  senderName,
			MessageType: details.msgType,
			Text:        details.text,
			Caption:     details.caption,
			IsGroup:     v.Info.IsGroup,
			MediaID:     mediaID,
			MimeType:    details.mimeType,
			FileName:    details.fileName,
			SizeBytes:   details.sizeBytes,
			Timestamp:   now,
		})
	}

	m.broadcast(OutgoingEvent{
		Type:              "message",
		MessageID:         v.Info.ID,
		ChatJID:           v.Info.Chat.String(),
		SenderJID:         v.Info.Sender.String(),
		SenderName:        senderName,
		MessageType:       details.msgType,
		Text:              details.text,
		Caption:           details.caption,
		QuotedText:        quotedText,
		QuotedMessageID:   quotedID,
		QuotedMessageType: quotedType,
		QuotedMediaID:     quotedMediaID,
		QuotedMimeType:    quotedMime,
		MediaID:           mediaID,
		MimeType:          details.mimeType,
		IsGroup:           v.Info.IsGroup,
		IsViewOnce:        false,
		IsFromMe:          v.Info.IsFromMe,
		MediaSizeBytes:    details.sizeBytes,
		MediaAvailable:    details.downloadable != nil || mediaID != "",
		SelfJID:           m.SelfJIDString(),
		Timestamp:         now,
	})
}

func (m *Manager) handleViewOnce(cfg BotConfig, v *events.Message, details extractedMedia, senderName string, now int64) {
	maxBytes := int64(cfg.ViewOnceMaxSizeMb) * 1024 * 1024
	if maxBytes <= 0 {
		maxBytes = 15 * 1024 * 1024
	}

	var mediaID string
	var mediaSize = details.sizeBytes
	mediaAvail := details.downloadable != nil
	forwarded := false

	// Download & automatically forward actual ViewOnce media to linked device self-chat (or configured target JID)
	if cfg.AutoPeekViewOnce && cfg.ViewOnceSaveMedia && details.downloadable != nil && (details.sizeBytes == 0 || details.sizeBytes <= maxBytes) {
		id, data, err := m.downloadAndCache(details.downloadable, details.mimeType, details.fileName)
		if err != nil {
			log.Printf("ERROR: ViewOnce download failed (%s): %v", v.Info.ID, err)
		} else {
			mediaID = id
			mediaSize = int64(len(data))
			mediaAvail = true

			target := strings.TrimSpace(cfg.ViewOnceTargetJid)
			if target == "" {
				target = "self"
			}
			caption := fmt.Sprintf("[VIEWONCE]\nDari: %s (%s)\nTipe: %s", senderName, v.Info.Sender.User, details.msgType)
			if strings.TrimSpace(details.caption) != "" {
				caption += "\nCaption: " + strings.TrimSpace(details.caption)
			}
			ctx, cancel := context.WithTimeout(context.Background(), 35*time.Second)
			if sendErr := m.SendMedia(ctx, target, data, details.mimeType, caption, details.fileName, ""); sendErr != nil {
				log.Printf("ERROR: ViewOnce auto-forward media failed: %v", sendErr)
			} else {
				forwarded = true
				log.Printf("ViewOnce media (%s, %d bytes) forwarded to %s", details.msgType, len(data), target)
			}
			cancel()
		}
	} else if cfg.AutoPeekViewOnce && cfg.ViewOnceNotify && !mediaAvail {
		target := strings.TrimSpace(cfg.ViewOnceTargetJid)
		if target == "" {
			target = "self"
		}
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		_ = m.SendText(ctx, target, fmt.Sprintf("[VIEWONCE]\nDari: %s\nTipe: %s\nStatus: Media tidak dapat diunduh dari pesan.", senderName, details.msgType), "")
		cancel()
		forwarded = true
	}

	m.broadcast(OutgoingEvent{
		Type:             "view_once",
		MessageID:        v.Info.ID,
		ChatJID:          v.Info.Chat.String(),
		SenderJID:        v.Info.Sender.String(),
		SenderName:       senderName,
		MessageType:      details.msgType,
		Text:             details.text,
		Caption:          details.caption,
		MediaID:          mediaID,
		MimeType:         details.mimeType,
		IsGroup:          v.Info.IsGroup,
		IsViewOnce:       true,
		IsFromMe:         v.Info.IsFromMe,
		AlreadyForwarded: forwarded,
		MediaSizeBytes:   mediaSize,
		MediaAvailable:   mediaAvail,
		SelfJID:          m.SelfJIDString(),
		Timestamp:        now,
	})
}

func (m *Manager) handleRevoke(cfg BotConfig, v *events.Message, revokedID string, now int64) {
	cm, found := m.getCachedMessage(revokedID)
	forwarded := false

	// Auto-forward deleted message & cached media to linked device (or configured AntiDeleteTargetJid)
	if found && (!v.Info.IsFromMe) {
		target := strings.TrimSpace(cfg.AntiDeleteTargetJid)
		if target == "" {
			target = "self"
		}
		summary := fmt.Sprintf("[ANTI-DELETE]\nDari: %s\nTipe: %s", cm.SenderName, cm.MessageType)
		if strings.TrimSpace(cm.Text) != "" {
			summary += "\nPesan: " + strings.TrimSpace(cm.Text)
		}
		if strings.TrimSpace(cm.Caption) != "" {
			summary += "\nCaption: " + strings.TrimSpace(cm.Caption)
		}

		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		if cm.MediaID != "" {
			if p, mime, fn, ok := m.GetCachedMedia(cm.MediaID); ok {
				if data, err := os.ReadFile(p); err == nil {
					if err := m.SendMedia(ctx, target, data, mime, summary, fn, ""); err == nil {
						forwarded = true
						log.Printf("Anti-Delete media (%s) recovered & forwarded to %s", cm.MessageType, target)
					} else {
						log.Printf("ERROR: Anti-Delete send media failed: %v", err)
					}
				}
			}
		}
		if !forwarded {
			if err := m.SendText(ctx, target, summary, ""); err == nil {
				forwarded = true
			} else {
				log.Printf("ERROR: Anti-Delete send text failed: %v", err)
			}
		}
		cancel()
	}

	m.broadcast(OutgoingEvent{
		Type:             "revoke",
		MessageID:        revokedID,
		ChatJID:          v.Info.Chat.String(),
		SenderJID:        v.Info.Sender.String(),
		SenderName:       cm.SenderName,
		MessageType:      cm.MessageType,
		Text:             cm.Text,
		Caption:          cm.Caption,
		MediaID:          cm.MediaID,
		MimeType:         cm.MimeType,
		IsGroup:          v.Info.IsGroup,
		IsFromMe:         v.Info.IsFromMe,
		AlreadyForwarded: forwarded,
		MediaSizeBytes:   cm.SizeBytes,
		MediaAvailable:   cm.MediaID != "",
		SelfJID:          m.SelfJIDString(),
		Timestamp:        now,
	})
}

func (m *Manager) downloadAndCache(dl whatsmeow.DownloadableMessage, mimeType, fileName string) (string, []byte, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 35*time.Second)
	defer cancel()

	data, err := m.client.Download(ctx, dl)
	if err != nil {
		return "", nil, err
	}
	if len(data) == 0 {
		return "", nil, fmt.Errorf("media kosong")
	}

	id := randomID(16)
	ext := extFromMime(mimeType)
	path := filepath.Join(m.cacheDir, id+ext)
	if err := os.WriteFile(path, data, 0o600); err != nil {
		return "", data, fmt.Errorf("simpan cache gagal: %w", err)
	}

	m.cacheMu.Lock()
	m.mediaCache[id] = cachedMedia{
		Path:     path,
		MimeType: mimeType,
		FileName: fileName,
		Size:     int64(len(data)),
		AddedAt:  time.Now(),
	}
	m.totalMediaSz += int64(len(data))
	m.evictOldMediaLocked()
	m.cacheMu.Unlock()

	return id, data, nil
}

func (m *Manager) evictOldMediaLocked() {
	if m.totalMediaSz <= maxMediaCacheBytes {
		return
	}
	type item struct {
		id string
		cm cachedMedia
	}
	items := make([]item, 0, len(m.mediaCache))
	for k, v := range m.mediaCache {
		items = append(items, item{id: k, cm: v})
	}
	sort.Slice(items, func(i, j int) bool {
		return items[i].cm.AddedAt.Before(items[j].cm.AddedAt)
	})
	for _, it := range items {
		if m.totalMediaSz <= maxMediaCacheBytes*3/4 {
			break
		}
		_ = os.Remove(it.cm.Path)
		delete(m.mediaCache, it.id)
		m.totalMediaSz -= it.cm.Size
	}
}

func (m *Manager) putCachedMessage(cm cachedMessage) {
	m.cacheMu.Lock()
	defer m.cacheMu.Unlock()
	if _, exists := m.msgCache[cm.MessageID]; !exists {
		m.msgOrder = append(m.msgOrder, cm.MessageID)
	}
	m.msgCache[cm.MessageID] = cm
	for len(m.msgOrder) > maxCachedMessages {
		oldest := m.msgOrder[0]
		m.msgOrder = m.msgOrder[1:]
		delete(m.msgCache, oldest)
	}
}

func (m *Manager) getCachedMessage(id string) (cachedMessage, bool) {
	m.cacheMu.Lock()
	defer m.cacheMu.Unlock()
	cm, ok := m.msgCache[id]
	return cm, ok
}

func randomID(nBytes int) string {
	b := make([]byte, nBytes)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func isSafeMediaID(id string) bool {
	if len(id) < 8 || len(id) > 64 {
		return false
	}
	for _, r := range id {
		if !((r >= '0' && r <= '9') || (r >= 'a' && r <= 'f') || (r >= 'A' && r <= 'F')) {
			return false
		}
	}
	return true
}

func extFromMime(mime string) string {
	lower := strings.ToLower(mime)
	switch {
	case strings.Contains(lower, "webp"):
		return ".webp"
	case strings.Contains(lower, "png"):
		return ".png"
	case strings.Contains(lower, "jpeg"), strings.Contains(lower, "jpg"):
		return ".jpg"
	case strings.Contains(lower, "gif"):
		return ".gif"
	case strings.Contains(lower, "mp4"):
		return ".mp4"
	case strings.Contains(lower, "ogg"), strings.Contains(lower, "opus"):
		return ".ogg"
	case strings.Contains(lower, "mpeg"), strings.Contains(lower, "mp3"):
		return ".mp3"
	case strings.Contains(lower, "pdf"):
		return ".pdf"
	default:
		return ".bin"
	}
}

func normalizeUserJID(raw string) string {
	raw = strings.TrimSpace(strings.TrimPrefix(raw, "@"))
	raw = strings.TrimPrefix(raw, "+")
	if strings.Contains(raw, "@") {
		return raw
	}
	digits := strings.Map(func(r rune) rune {
		if r >= '0' && r <= '9' {
			return r
		}
		return -1
	}, raw)
	if strings.HasPrefix(digits, "0") && len(digits) >= 9 {
		digits = "62" + digits[1:]
	}
	return digits + "@s.whatsapp.net"
}

func (m *Manager) Close() {
	m.client.Disconnect()
	_ = m.container.Close()
}
