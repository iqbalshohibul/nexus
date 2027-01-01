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
	"go.mau.fi/whatsmeow/proto/waCompanionReg"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	waLog "go.mau.fi/whatsmeow/util/log"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protoreflect"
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
	AntiEditEnabled         bool   `json:"antiEditEnabled"`
	AntiEditTargetJid       string `json:"antiEditTargetJid"`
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
	CompanionProfile        string `json:"companionProfile"`
}

func DefaultBotConfig() BotConfig {
	return BotConfig{
		BotEnabled:              true,
		Prefix:                  ".",
		AllowSelfChatCommands:   true,
		AntiDeleteEnabled:       true,
		AntiDeletePrivate:       true,
		AntiDeleteGroup:         true,
		AntiDeleteSaveMedia:     true,
		AntiEditEnabled:         true,
		ViewOnceEnabled:         true,
		AutoPeekViewOnce:        true,
		ViewOnceNotify:          true,
		ViewOnceSaveMedia:       true,
		ViewOnceMaxSizeMb:       20,
		StickerEnabled:          true,
		AutoSticker:             false,
		DownloaderEnabled:       true,
		GroupEnabled:            true,
		AiEnabled:               true,
		StickerMaxDurationSec:   120,
		StickerTargetKb:         850,
		StickerMaxKb:            1000,
		StickerMaxFps:           15,
		StickerWebpQuality:      72,
		StickerIncludeAudioOpus: true,
		CompanionProfile:        "SAFARI_MACOS",
	}
}

var wibLocation = func() *time.Location {
	if loc, err := time.LoadLocation("Asia/Jakarta"); err == nil {
		return loc
	}
	return time.FixedZone("WIB", 7*3600)
}()

func formatWIB(ms int64, layout string) string {
	if ms <= 0 {
		ms = time.Now().UnixMilli()
	}
	return time.UnixMilli(ms).In(wibLocation).Format(layout) + " WIB"
}

type OutgoingEvent struct {
	Type              string `json:"type"`
	MessageID         string `json:"messageId,omitempty"`
	ChatJID           string `json:"chatJid,omitempty"`
	SenderJID         string `json:"senderJid,omitempty"`
	SenderName        string `json:"senderName,omitempty"`
	SourceLabel       string `json:"sourceLabel,omitempty"`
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
	IsStatus          bool   `json:"isStatus,omitempty"`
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
	OriginalTimestamp int64  `json:"originalTimestamp,omitempty"`
	Timestamp         int64  `json:"timestamp"`
}

type cachedMessage struct {
	MessageID   string
	ChatJID     string
	SenderJID   string
	SenderName  string
	SourceLabel string
	MessageType string
	Text        string
	Caption     string
	IsGroup     bool
	IsStatus    bool
	IsViewOnce  bool
	IsFromMe    bool
	MediaID     string
	MediaPath   string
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
	maxCachedMessages   = 1500
	maxCacheAgeHours    = 24
	maxMediaCacheBytes  = 160 * 1024 * 1024 // 160 MiB soft cap for statuses + chats + stickers
	maxAntiDeleteSize   = 20 * 1024 * 1024  // 20 MiB cap per cached message/status video
	maxStickerInputSize = 64 * 1024 * 1024  // 64 MiB cap for up to 120s sticker source videos
)

type Manager struct {
	client    *whatsmeow.Client
	container *sqlstore.Container
	cacheDB   *sql.DB
	mu        sync.RWMutex
	cfgMu     sync.RWMutex
	config    BotConfig
	listeners map[chan OutgoingEvent]struct{}
	listMu    sync.RWMutex

	cacheDir     string
	cacheMu      sync.Mutex
	mediaCache   map[string]cachedMedia
	totalMediaSz int64

	groupNameMu sync.RWMutex
	groupNames  map[string]string

	forwardedMu    sync.Mutex
	forwardedVOIds map[string]time.Time

	pendingVOMu    sync.Mutex
	pendingVO      map[string]bool
	requestedVOIds map[string]time.Time
}

func NewManager(ctx context.Context, dbDSN string, tempDir string) (*Manager, error) {
	dbLog := waLog.Stdout("WA-DB", "WARN", true)

	db, err := sql.Open("sqlite", dbDSN)
	if err != nil {
		return nil, fmt.Errorf("open sqlite: %w", err)
	}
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

	// Separate persistent SQLite cache next to nexus_wa.db (keeps 24h anti-delete & self-reply media)
	cacheDB := openPersistentCacheDB(dbDSN)

	defaultCfg := DefaultBotConfig()
	applyCompanionProfile(defaultCfg.CompanionProfile)

	m := &Manager{
		client:         client,
		container:      container,
		cacheDB:        cacheDB,
		config:         defaultCfg,
		listeners:      make(map[chan OutgoingEvent]struct{}),
		cacheDir:       cacheDir,
		mediaCache:     make(map[string]cachedMedia, 64),
		groupNames:     make(map[string]string, 32),
		forwardedVOIds: make(map[string]time.Time, 32),
		pendingVO:      make(map[string]bool, 32),
		requestedVOIds: make(map[string]time.Time, 32),
	}
	m.restoreMediaIndexFromDB()
	client.AddEventHandler(m.handleWhatsAppEvent)
	return m, nil
}

func openPersistentCacheDB(waDSN string) *sql.DB {
	baseDir := "."
	raw := strings.TrimPrefix(waDSN, "file:")
	if idx := strings.Index(raw, "?"); idx >= 0 {
		raw = raw[:idx]
	}
	if dir := filepath.Dir(raw); dir != "" {
		baseDir = dir
	}
	cachePath := filepath.Join(baseDir, "nexus_ad_cache.db")
	dsn := "file:" + cachePath + "?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)"
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		log.Printf("WARN: open anti-delete cache db failed: %v", err)
		return nil
	}
	db.SetMaxOpenConns(1)
	schema := `
	CREATE TABLE IF NOT EXISTS ad_messages (
		message_id TEXT PRIMARY KEY,
		chat_jid TEXT,
		sender_jid TEXT,
		sender_name TEXT,
		source_label TEXT,
		message_type TEXT,
		text_content TEXT,
		caption TEXT,
		is_group INTEGER,
		is_status INTEGER,
		is_view_once INTEGER DEFAULT 0,
		is_from_me INTEGER,
		media_id TEXT,
		media_path TEXT,
		mime_type TEXT,
		file_name TEXT,
		size_bytes INTEGER,
		timestamp INTEGER
	);
	CREATE INDEX IF NOT EXISTS idx_ad_ts ON ad_messages(timestamp);
	`
	if _, err := db.Exec(schema); err != nil {
		log.Printf("WARN: create anti-delete cache schema failed: %v", err)
		_ = db.Close()
		return nil
	}
	_, _ = db.Exec("ALTER TABLE ad_messages ADD COLUMN is_view_once INTEGER DEFAULT 0")
	return db
}

func (m *Manager) restoreMediaIndexFromDB() {
	if m.cacheDB == nil {
		return
	}
	cutoff := time.Now().Add(-maxCacheAgeHours * time.Hour).UnixMilli()
	// Clean expired rows & orphan media files
	rowsOld, err := m.cacheDB.Query("SELECT media_path FROM ad_messages WHERE timestamp < ? AND media_path != ''", cutoff)
	if err == nil {
		for rowsOld.Next() {
			var p string
			if err := rowsOld.Scan(&p); err == nil && p != "" {
				_ = os.Remove(p)
			}
		}
		_ = rowsOld.Close()
	}
	_, _ = m.cacheDB.Exec("DELETE FROM ad_messages WHERE timestamp < ?", cutoff)

	rows, err := m.cacheDB.Query("SELECT media_id, media_path, mime_type, file_name, size_bytes, timestamp FROM ad_messages WHERE media_id != '' AND media_path != '' ORDER BY timestamp ASC")
	if err != nil {
		return
	}
	defer rows.Close()

	m.cacheMu.Lock()
	defer m.cacheMu.Unlock()
	for rows.Next() {
		var id, p, mime, fn string
		var sz, ts int64
		if err := rows.Scan(&id, &p, &mime, &fn, &sz, &ts); err != nil {
			continue
		}
		if st, err := os.Stat(p); err == nil && !st.IsDir() {
			m.mediaCache[id] = cachedMedia{
				Path:     p,
				MimeType: mime,
				FileName: fn,
				Size:     st.Size(),
				AddedAt:  time.UnixMilli(ts),
			}
			m.totalMediaSz += st.Size()
		}
	}
	m.evictOldMediaLocked()
	log.Printf("INFO: Restored %d cached media files (%d KB) from persistent SQLite cache.", len(m.mediaCache), m.totalMediaSz/1024)
}

func normalizeCompanionProfile(profile string) string {
	switch strings.ToUpper(strings.TrimSpace(profile)) {
	case "SAFARI_MACOS", "SAFARI", "MACOS":
		return "SAFARI_MACOS"
	case "CHROME_ANDROID":
		return "CHROME_ANDROID"
	case "WINDOWS", "WINDOWS_DESKTOP", "DESKTOP":
		return "WINDOWS"
	case "ANDROID":
		return "ANDROID"
	case "CHROME", "CHROME_LINUX":
		return "CHROME"
	default:
		return "SAFARI_MACOS"
	}
}

func applyCompanionProfile(profile string) (whatsmeow.PairClientType, string) {
	switch normalizeCompanionProfile(profile) {
	case "SAFARI_MACOS":
		store.DeviceProps.Os = proto.String("Mac OS")
		store.DeviceProps.PlatformType = waCompanionReg.DeviceProps_SAFARI.Enum()
		return whatsmeow.PairClientSafari, "Safari (macOS)"
	case "CHROME_ANDROID":
		store.DeviceProps.Os = proto.String("Android")
		store.DeviceProps.PlatformType = waCompanionReg.DeviceProps_CHROME.Enum()
		return whatsmeow.PairClientChrome, "Chrome (Android)"
	case "WINDOWS":
		store.DeviceProps.Os = proto.String("Windows")
		store.DeviceProps.PlatformType = waCompanionReg.DeviceProps_DESKTOP.Enum()
		return whatsmeow.PairClientChrome, "Chrome (Windows)"
	case "ANDROID":
		store.DeviceProps.Os = proto.String("Android")
		store.DeviceProps.PlatformType = waCompanionReg.DeviceProps_ANDROID_PHONE.Enum()
		return whatsmeow.PairClientAndroid, "Android (NEXUS)"
	default:
		store.DeviceProps.Os = proto.String("Linux")
		store.DeviceProps.PlatformType = waCompanionReg.DeviceProps_CHROME.Enum()
		return whatsmeow.PairClientChrome, "Chrome (Linux)"
	}
}

func (m *Manager) UpdateConfig(cfg BotConfig) {
	m.cfgMu.Lock()
	defer m.cfgMu.Unlock()
	if strings.TrimSpace(cfg.Prefix) == "" {
		cfg.Prefix = "."
	}
	if cfg.ViewOnceMaxSizeMb <= 0 {
		cfg.ViewOnceMaxSizeMb = 20
	}
	cfg.CompanionProfile = normalizeCompanionProfile(cfg.CompanionProfile)
	applyCompanionProfile(cfg.CompanionProfile)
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

func (m *Manager) RequestPhonePairing(ctx context.Context, phone string, companionProfile string) (string, bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()

	profile := strings.TrimSpace(companionProfile)
	if profile == "" {
		profile = m.GetConfig().CompanionProfile
	}
	profile = normalizeCompanionProfile(profile)
	pairType, pairName := applyCompanionProfile(profile)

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

	log.Printf("Requesting PairPhone (digits_len=%d, profile=%s, client=%s)...", len(digits), profile, pairName)
	code, err := m.client.PairPhone(ctx, digits, true, pairType, pairName)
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

func (m *Manager) LogoutSession(ctx context.Context) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	var err error
	if m.client.Store.ID != nil {
		err = m.client.Logout(ctx)
	}
	if err != nil || m.client.Store.ID != nil {
		m.client.Disconnect()
		_ = m.client.Store.Delete(ctx)
	}
	m.broadcast(OutgoingEvent{
		Type:      "disconnected",
		Status:    "DISCONNECTED",
		Reason:    "Session reset (logout)",
		Timestamp: time.Now().UnixMilli(),
	})
	return err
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

func (m *Manager) React(ctx context.Context, chatJIDStr, senderJIDStr, messageID, emoji string) error {
	if strings.TrimSpace(messageID) == "" || strings.TrimSpace(chatJIDStr) == "" {
		return fmt.Errorf("chatJid and messageId required")
	}
	chatJID, err := m.resolveTargetJID(chatJIDStr)
	if err != nil {
		return err
	}
	senderJID := types.EmptyJID
	if strings.TrimSpace(senderJIDStr) != "" {
		if parsed, pErr := m.resolveTargetJID(senderJIDStr); pErr == nil {
			if m.client.Store.ID != nil && parsed.ToNonAD() == m.client.Store.ID.ToNonAD() {
				senderJID = types.EmptyJID
			} else {
				senderJID = parsed
			}
		}
	}
	msg := m.client.BuildReaction(chatJID, senderJID, types.MessageID(messageID), emoji)
	_, err = m.client.SendMessage(ctx, chatJID, msg)
	return err
}

func (m *Manager) SetTyping(ctx context.Context, chatJIDStr string, composing bool) error {
	chatJID, err := m.resolveTargetJID(chatJIDStr)
	if err != nil {
		return err
	}
	state := types.ChatPresencePaused
	if composing {
		state = types.ChatPresenceComposing
	}
	return m.client.SendChatPresence(ctx, chatJID, state, types.ChatPresenceMediaText)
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

func extractWebpDimensions(webpData []byte) (uint32, uint32) {
	if len(webpData) >= 30 &&
		string(webpData[0:4]) == "RIFF" &&
		string(webpData[8:12]) == "WEBP" &&
		string(webpData[12:16]) == "VP8X" {
		w := 1 + (uint32(webpData[24]) | (uint32(webpData[25]) << 8) | (uint32(webpData[26]) << 16))
		h := 1 + (uint32(webpData[27]) | (uint32(webpData[28]) << 8) | (uint32(webpData[29]) << 16))
		if w >= 64 && w <= 2048 && h >= 64 && h <= 2048 {
			return w, h
		}
	}
	return 512, 512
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
	w, h := extractWebpDimensions(webpData)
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
			Width:         proto.Uint32(w),
			Height:        proto.Uint32(h),
			IsAnimated:    proto.Bool(isAnimated),
			ContextInfo:   ctxInfo,
		},
	}
	_, err = m.client.SendMessage(ctx, jid, msg)
	return err
}

// SendSoundSticker sends a native WhatsApp Sound Sticker using Message unknown field 134 -> field 1 -> field 26
// (StickerMessage with appended field 24=0, 25=emoji, 26=AudioMessage Ogg/Opus).
func (m *Manager) SendSoundSticker(
	ctx context.Context,
	chatJIDStr string,
	webpData []byte,
	oggAudioData []byte,
	audioSeconds uint32,
	isAnimated bool,
	emoji string,
	quotedID string,
) error {
	if len(webpData) == 0 {
		return fmt.Errorf("data sticker WebP kosong")
	}
	if len(oggAudioData) == 0 {
		return m.SendSticker(ctx, chatJIDStr, webpData, isAnimated, quotedID)
	}
	jid, err := m.resolveTargetJID(chatJIDStr)
	if err != nil {
		return err
	}

	stkUp, err := m.client.Upload(ctx, webpData, whatsmeow.MediaImage)
	if err != nil {
		return fmt.Errorf("upload sticker webp gagal: %w", err)
	}
	audUp, err := m.client.Upload(ctx, oggAudioData, whatsmeow.MediaAudio)
	if err != nil {
		return fmt.Errorf("upload audio ogg gagal: %w", err)
	}

	w, h := extractWebpDimensions(webpData)
	var ctxInfo *waE2E.ContextInfo
	if quotedID != "" {
		ctxInfo = &waE2E.ContextInfo{
			StanzaID: proto.String(quotedID),
		}
	}

	stickerMsg := &waE2E.StickerMessage{
		URL:           proto.String(stkUp.URL),
		DirectPath:    proto.String(stkUp.DirectPath),
		MediaKey:      stkUp.MediaKey,
		Mimetype:      proto.String("image/webp"),
		FileEncSHA256: stkUp.FileEncSHA256,
		FileSHA256:    stkUp.FileSHA256,
		FileLength:    proto.Uint64(stkUp.FileLength),
		Width:         proto.Uint32(w),
		Height:        proto.Uint32(h),
		IsAnimated:    proto.Bool(isAnimated),
		ContextInfo:   ctxInfo,
	}
	stickerBytes, err := proto.Marshal(stickerMsg)
	if err != nil {
		return fmt.Errorf("marshal StickerMessage gagal: %w", err)
	}

	if audioSeconds == 0 {
		audioSeconds = 1
	}
	audioMsg := &waE2E.AudioMessage{
		URL:           proto.String(audUp.URL),
		DirectPath:    proto.String(audUp.DirectPath),
		MediaKey:      audUp.MediaKey,
		Mimetype:      proto.String("audio/ogg; codecs=opus"),
		FileEncSHA256: audUp.FileEncSHA256,
		FileSHA256:    audUp.FileSHA256,
		FileLength:    proto.Uint64(audUp.FileLength),
		Seconds:       proto.Uint32(audioSeconds),
		PTT:           proto.Bool(false),
	}
	audioBytes, err := proto.Marshal(audioMsg)
	if err != nil {
		return fmt.Errorf("marshal AudioMessage gagal: %w", err)
	}

	cleanEmoji := strings.TrimSpace(emoji)
	if cleanEmoji == "" {
		cleanEmoji = "🔊"
	}

	stickerPayload := make([]byte, len(stickerBytes), len(stickerBytes)+len(audioBytes)+32)
	copy(stickerPayload, stickerBytes)
	stickerPayload = protowire.AppendTag(stickerPayload, 24, protowire.VarintType)
	stickerPayload = protowire.AppendVarint(stickerPayload, 0)
	stickerPayload = protowire.AppendTag(stickerPayload, 25, protowire.BytesType)
	stickerPayload = protowire.AppendBytes(stickerPayload, []byte(cleanEmoji))
	stickerPayload = protowire.AppendTag(stickerPayload, 26, protowire.BytesType)
	stickerPayload = protowire.AppendBytes(stickerPayload, audioBytes)

	var innerMsg []byte
	innerMsg = protowire.AppendTag(innerMsg, 26, protowire.BytesType)
	innerMsg = protowire.AppendBytes(innerMsg, stickerPayload)

	var futureProofWrap []byte
	futureProofWrap = protowire.AppendTag(futureProofWrap, 1, protowire.BytesType)
	futureProofWrap = protowire.AppendBytes(futureProofWrap, innerMsg)

	var rawUnknown []byte
	rawUnknown = protowire.AppendTag(rawUnknown, 134, protowire.BytesType)
	rawUnknown = protowire.AppendBytes(rawUnknown, futureProofWrap)

	msg := &waE2E.Message{}
	msg.ProtoReflect().SetUnknown(protoreflect.RawFields(rawUnknown))

	_, err = m.client.SendMessage(ctx, jid, msg)
	return err
}

func (m *Manager) SendMedia(ctx context.Context, chatJIDStr string, data []byte, mimeType, caption, fileName, quotedID string, pttOverride *bool) (types.MessageID, error) {
	if len(data) == 0 {
		return "", fmt.Errorf("data media kosong")
	}
	jid, err := m.resolveTargetJID(chatJIDStr)
	if err != nil {
		return "", err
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
		err := m.SendSticker(ctx, jid.String(), data, false, quotedID)
		return "", err
	case strings.HasPrefix(lowerMime, "image/"):
		up, err := m.client.Upload(ctx, data, whatsmeow.MediaImage)
		if err != nil {
			return "", fmt.Errorf("upload image gagal: %w", err)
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
			return "", fmt.Errorf("upload video gagal: %w", err)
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
			return "", fmt.Errorf("upload audio gagal: %w", err)
		}
		ptt := strings.Contains(lowerMime, "ogg") || strings.Contains(lowerMime, "opus")
		if pttOverride != nil {
			ptt = *pttOverride
		}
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
			return "", fmt.Errorf("upload document gagal: %w", err)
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

	resp, err := m.client.SendMessage(ctx, jid, msg)
	return resp.ID, err
}

func (m *Manager) GetCachedMedia(mediaID string) (path string, mimeType string, fileName string, ok bool) {
	if !isSafeMediaID(mediaID) {
		return "", "", "", false
	}
	m.cacheMu.Lock()
	entry, exists := m.mediaCache[mediaID]
	m.cacheMu.Unlock()
	if !exists {
		// Try SQLite fallback in case map evicted or reopened
		if m.cacheDB != nil {
			var p, mime, fn string
			err := m.cacheDB.QueryRow("SELECT media_path, mime_type, file_name FROM ad_messages WHERE media_id = ? LIMIT 1", mediaID).Scan(&p, &mime, &fn)
			if err == nil && p != "" {
				if _, sErr := os.Stat(p); sErr == nil {
					return p, mime, fn, true
				}
			}
		}
		return "", "", "", false
	}
	if _, err := os.Stat(entry.Path); err != nil {
		return "", "", "", false
	}
	return entry.Path, entry.MimeType, entry.FileName, true
}

func (m *Manager) GetCachedMediaByMessageID(msgID string) (mediaID string, path string, mimeType string, fileName string, ok bool) {
	cleanID := strings.TrimSpace(msgID)
	if cleanID == "" {
		return "", "", "", "", false
	}
	if isSafeMediaID(cleanID) {
		if p, mime, fn, found := m.GetCachedMedia(cleanID); found {
			return cleanID, p, mime, fn, true
		}
	}
	if m.cacheDB == nil {
		return "", "", "", "", false
	}
	var mid, p, mime, fn string
	err := m.cacheDB.QueryRow(`
		SELECT media_id, media_path, mime_type, file_name
		FROM ad_messages
		WHERE message_id = ? AND media_id != '' AND media_path != ''
		LIMIT 1
	`, cleanID).Scan(&mid, &p, &mime, &fn)
	if err != nil || p == "" {
		return "", "", "", "", false
	}
	if _, sErr := os.Stat(p); sErr != nil {
		return "", "", "", "", false
	}
	return mid, p, mime, fn, true
}

func (m *Manager) GetLatestCachedViewOnce() (cachedMessage, bool) {
	if m.cacheDB == nil {
		return cachedMessage{}, false
	}
	var cm cachedMessage
	var isGroup, isStatus, isVO, isFromMe int
	err := m.cacheDB.QueryRow(`
		SELECT message_id, chat_jid, sender_jid, sender_name, source_label, message_type, text_content, caption,
		       is_group, is_status, COALESCE(is_view_once, 0), is_from_me, media_id, media_path, mime_type, file_name, size_bytes, timestamp
		FROM ad_messages
		WHERE COALESCE(is_view_once, 0) = 1 AND media_id != '' AND media_path != ''
		ORDER BY timestamp DESC
		LIMIT 1
	`).Scan(
		&cm.MessageID, &cm.ChatJID, &cm.SenderJID, &cm.SenderName, &cm.SourceLabel, &cm.MessageType,
		&cm.Text, &cm.Caption, &isGroup, &isStatus, &isVO, &isFromMe, &cm.MediaID, &cm.MediaPath,
		&cm.MimeType, &cm.FileName, &cm.SizeBytes, &cm.Timestamp,
	)
	if err != nil {
		return cachedMessage{}, false
	}
	if _, sErr := os.Stat(cm.MediaPath); sErr != nil {
		return cachedMessage{}, false
	}
	cm.IsGroup = isGroup != 0
	cm.IsStatus = isStatus != 0
	cm.IsViewOnce = isVO != 0
	cm.IsFromMe = isFromMe != 0
	return cm, true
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
	case *events.UndecryptableMessage:
		go m.handleUndecryptableMessage(v)
	case *events.Message:
		m.dispatchMessageEvent(v)
	}
}

type extractedMedia struct {
	msgType       string
	caption       string
	mimeType      string
	fileName      string
	sizeBytes     int64
	downloadable  whatsmeow.DownloadableMessage
	ctxInfo       *waE2E.ContextInfo
	text          string
	mediaViewOnce bool
	hasURL        bool
	hasDirectPath bool
	hasMediaKey   bool
}

func unwrapMessage(root *waE2E.Message) (*waE2E.Message, bool) {
	cur := root
	isVO := false
	for i := 0; i < 10 && cur != nil; i++ {
		if dsm := cur.GetDeviceSentMessage(); dsm != nil && dsm.GetMessage() != nil {
			cur = dsm.GetMessage()
			continue
		}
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
		if ed := cur.GetEditedMessage(); ed != nil && ed.GetMessage() != nil {
			cur = ed.GetMessage()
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
		res.mediaViewOnce = img.GetViewOnce()
		res.hasURL = img.GetURL() != ""
		res.hasDirectPath = img.GetDirectPath() != ""
		res.hasMediaKey = len(img.GetMediaKey()) > 0
		if res.hasURL || res.hasDirectPath {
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
		res.mediaViewOnce = vid.GetViewOnce()
		res.hasURL = vid.GetURL() != ""
		res.hasDirectPath = vid.GetDirectPath() != ""
		res.hasMediaKey = len(vid.GetMediaKey()) > 0
		if res.hasURL || res.hasDirectPath {
			res.downloadable = vid
		}
	case msg.GetPtvMessage() != nil:
		ptv := msg.GetPtvMessage()
		res.msgType = "VIDEO"
		res.caption = ptv.GetCaption()
		res.mimeType = ptv.GetMimetype()
		if res.mimeType == "" {
			res.mimeType = "video/mp4"
		}
		res.sizeBytes = int64(ptv.GetFileLength())
		res.ctxInfo = ptv.GetContextInfo()
		res.mediaViewOnce = ptv.GetViewOnce()
		res.hasURL = ptv.GetURL() != ""
		res.hasDirectPath = ptv.GetDirectPath() != ""
		res.hasMediaKey = len(ptv.GetMediaKey()) > 0
		if res.hasURL || res.hasDirectPath {
			res.downloadable = ptv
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
		res.mediaViewOnce = aud.GetViewOnce()
		res.hasURL = aud.GetURL() != ""
		res.hasDirectPath = aud.GetDirectPath() != ""
		res.hasMediaKey = len(aud.GetMediaKey()) > 0
		if res.hasURL || res.hasDirectPath {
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
		res.hasURL = stk.GetURL() != ""
		res.hasDirectPath = stk.GetDirectPath() != ""
		res.hasMediaKey = len(stk.GetMediaKey()) > 0
		if res.hasURL || res.hasDirectPath {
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
		res.hasURL = doc.GetURL() != ""
		res.hasDirectPath = doc.GetDirectPath() != ""
		res.hasMediaKey = len(doc.GetMediaKey()) > 0
		if res.hasURL || res.hasDirectPath {
			res.downloadable = doc
		}
	}
	return res
}

func (m *Manager) resolveSourceLabel(chatJID types.JID, isGroup bool) (label string, isStatus bool) {
	if chatJID.String() == "status@broadcast" {
		return "Status WA (Story)", true
	}
	if isGroup || chatJID.Server == types.GroupServer {
		name := m.lookupGroupName(chatJID)
		if name != "" {
			return fmt.Sprintf("Grup (%s)", name), false
		}
		return "Grup WhatsApp", false
	}
	return "Chat Pribadi", false
}

func (m *Manager) lookupGroupName(groupJID types.JID) string {
	key := groupJID.String()
	m.groupNameMu.RLock()
	if name, ok := m.groupNames[key]; ok {
		m.groupNameMu.RUnlock()
		return name
	}
	m.groupNameMu.RUnlock()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	info, err := m.client.GetGroupInfo(ctx, groupJID)
	if err != nil || info == nil || strings.TrimSpace(info.Name) == "" {
		return ""
	}
	m.groupNameMu.Lock()
	m.groupNames[key] = info.Name
	m.groupNameMu.Unlock()
	return info.Name
}

func (m *Manager) markForwardedVO(id types.MessageID) {
	if id == "" {
		return
	}
	m.forwardedMu.Lock()
	defer m.forwardedMu.Unlock()
	m.forwardedVOIds[string(id)] = time.Now()
	if len(m.forwardedVOIds) > 200 {
		cutoff := time.Now().Add(-30 * time.Minute)
		for k, t := range m.forwardedVOIds {
			if t.Before(cutoff) {
				delete(m.forwardedVOIds, k)
			}
		}
	}
}

func (m *Manager) isForwardedVO(id string) bool {
	m.forwardedMu.Lock()
	defer m.forwardedMu.Unlock()
	_, ok := m.forwardedVOIds[id]
	return ok
}

func (m *Manager) dispatchMessageEvent(v *events.Message) {
	if v.Message == nil && v.RawMessage == nil {
		return
	}
	wasRequestedVO := false
	// Mark PDO resend resolved if this matches a pending ViewOnce unavailable request
	if v.Info.ID != "" {
		m.resolvePendingVO(v.Info.ID)
		if m.consumeRequestedVO(v.Info.ID) {
			wasRequestedVO = true
		}
	}
	if v.UnavailableRequestID != "" {
		log.Printf("INFO: Unavailable PDO resend arrived (reqID=%s, msgID=%s, chat=%s)", v.UnavailableRequestID, v.Info.ID, v.Info.Chat)
		m.resolvePendingVO(v.UnavailableRequestID)
		if m.consumeRequestedVO(v.UnavailableRequestID) {
			wasRequestedVO = true
		}
		wasRequestedVO = true
	}

	// Skip echo of our own forwarded ViewOnce copies
	if m.isForwardedVO(v.Info.ID) {
		return
	}

	cfg := m.GetConfig()
	now := v.Info.Timestamp.UnixMilli()
	if now <= 0 {
		now = time.Now().UnixMilli()
	}

	innerMsg, unwrappedVO := unwrapMessage(v.Message)
	rawInner, rawUnwrappedVO := unwrapMessage(v.RawMessage)
	if innerMsg == nil {
		innerMsg = rawInner
	}

	// Check ProtocolMessage REVOKE (Anti-Delete) & MESSAGE_EDIT (Anti-Edit)
	pm := innerMsg.GetProtocolMessage()
	if pm == nil && v.Message != nil {
		pm = v.Message.GetProtocolMessage()
	}
	if pm != nil {
		switch pm.GetType() {
		case waE2E.ProtocolMessage_REVOKE:
			if !cfg.AntiDeleteEnabled {
				return
			}
			revokedID := pm.GetKey().GetID()
			go m.handleRevoke(cfg, v, revokedID, now)
			return
		case waE2E.ProtocolMessage_MESSAGE_EDIT:
			if !cfg.AntiEditEnabled {
				return
			}
			go m.handleMessageEdit(cfg, v, pm, now)
			return
		}
	}

	details := extractMessageDetails(innerMsg)
	rawDetails := extractMessageDetails(rawInner)

	// If unwrapped Message lacks media but RawMessage has it, prefer RawMessage details
	if details.downloadable == nil && rawDetails.downloadable != nil {
		details = rawDetails
	}
	if details.ctxInfo == nil && rawDetails.ctxInfo != nil {
		details.ctxInfo = rawDetails.ctxInfo
	}

	// Detect ViewOnce across ALL WhatsApp MD formats + late PDO resends
	isViewOnce := v.IsViewOnce || v.IsViewOnceV2 || v.IsViewOnceV2Extension ||
		unwrappedVO || rawUnwrappedVO ||
		details.mediaViewOnce || rawDetails.mediaViewOnce ||
		(wasRequestedVO && details.downloadable != nil)

	senderName := strings.TrimSpace(v.Info.PushName)
	if senderName == "" {
		senderName = v.Info.Sender.User
	}
	sourceLabel, isStatus := m.resolveSourceLabel(v.Info.Chat, v.Info.IsGroup)

	if isViewOnce {
		log.Printf("ViewOnce DETECTED (id=%s, type=%s, from=%s, source=%s, isFromMe=%v, pdo=%v, flags=[vo=%v,v2=%v,v2e=%v,wrap=%v,rawWrap=%v,mediaVO=%v], url=%v, dp=%v, key=%v, len=%d)",
			v.Info.ID, details.msgType, senderName, sourceLabel, v.Info.IsFromMe, wasRequestedVO,
			v.IsViewOnce, v.IsViewOnceV2, v.IsViewOnceV2Extension, unwrappedVO, rawUnwrappedVO, details.mediaViewOnce,
			details.hasURL, details.hasDirectPath, details.hasMediaKey, details.sizeBytes)
		if cfg.ViewOnceEnabled {
			go m.handleViewOnce(cfg, v, details, senderName, sourceLabel, isStatus, now)
			return
		}
	}

	// Ignore our own bot reaction / bot formatted echo messages
	cmdText := strings.TrimSpace(details.text)
	if cmdText == "" {
		cmdText = strings.TrimSpace(details.caption)
	}
	isCommand := cfg.BotEnabled &&
		strings.HasPrefix(cmdText, cfg.Prefix) &&
		!strings.HasPrefix(cmdText, "[ANTI-DELETE]") &&
		!strings.HasPrefix(cmdText, "[ANTI-EDIT]") &&
		!strings.HasPrefix(cmdText, "[VIEWONCE]")

	// Always cache recent media (including IsFromMe & incoming videos up to 64 MB when StickerEnabled) so replying .stiker / .peek works reliably
	var mediaID, mediaPath string
	shouldCacheForSelfReply := v.Info.IsFromMe && details.downloadable != nil && (details.sizeBytes == 0 || details.sizeBytes <= maxStickerInputSize)
	shouldCacheForStickerReply := cfg.StickerEnabled && details.downloadable != nil && (details.sizeBytes == 0 || details.sizeBytes <= maxStickerInputSize)
	shouldCacheForAntiDelete := cfg.AntiDeleteEnabled && cfg.AntiDeleteSaveMedia && !v.Info.IsFromMe &&
		((isStatus) || (v.Info.IsGroup && cfg.AntiDeleteGroup) || (!v.Info.IsGroup && cfg.AntiDeletePrivate)) &&
		details.downloadable != nil && (details.sizeBytes == 0 || details.sizeBytes <= maxAntiDeleteSize)
	isCmdWithMedia := isCommand && details.downloadable != nil && (details.sizeBytes == 0 || details.sizeBytes <= maxStickerInputSize)

	if shouldCacheForSelfReply || shouldCacheForStickerReply || shouldCacheForAntiDelete || isCmdWithMedia {
		if id, p, _, err := m.downloadAndCache(details.downloadable, details.mimeType, details.fileName); err == nil {
			mediaID = id
			mediaPath = p
		} else {
			log.Printf("WARN: cache incoming media failed (id=%s, type=%s, fromMe=%v): %v", v.Info.ID, details.msgType, v.Info.IsFromMe, err)
		}
	}

	// Persist message metadata (for 24h anti-delete / anti-edit & quoted media lookup)
	if v.Info.ID != "" && (cfg.AntiDeleteEnabled || cfg.AntiEditEnabled || shouldCacheForSelfReply || shouldCacheForStickerReply || mediaID != "") {
		m.putCachedMessage(cachedMessage{
			MessageID:   v.Info.ID,
			ChatJID:     v.Info.Chat.String(),
			SenderJID:   v.Info.Sender.String(),
			SenderName:  senderName,
			SourceLabel: sourceLabel,
			MessageType: details.msgType,
			Text:        details.text,
			Caption:     details.caption,
			IsGroup:     v.Info.IsGroup,
			IsStatus:    isStatus,
			IsFromMe:    v.Info.IsFromMe,
			MediaID:     mediaID,
			MediaPath:   mediaPath,
			MimeType:    details.mimeType,
			FileName:    details.fileName,
			SizeBytes:   details.sizeBytes,
			Timestamp:   now,
		})
	}

	// Filter self-chat / own messages when AllowSelfChatCommands is explicitly disabled
	if v.Info.IsFromMe && !cfg.AllowSelfChatCommands {
		return
	}

	// Instant hourglass reaction underneath command message while bot processes!
	if isCommand {
		go func(chat, sender types.JID, msgID string) {
			ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
			defer cancel()
			senderStr := sender.String()
			if v.Info.IsFromMe {
				senderStr = ""
			}
			_ = m.React(ctx, chat.String(), senderStr, msgID, "⏳")
			_ = m.SetTyping(ctx, chat.String(), true)
		}(v.Info.Chat, v.Info.Sender, v.Info.ID)
	}

	// Extract quoted message media (for replying .sticker / .stiker / .toimg / .peek)
	var quotedID, quotedText, quotedType, quotedMediaID, quotedMime, quotedErr string
	if details.ctxInfo != nil {
		quotedID = details.ctxInfo.GetStanzaID()
		if details.ctxInfo.GetQuotedMessage() != nil {
			qInner, _ := unwrapMessage(details.ctxInfo.GetQuotedMessage())
			qDetails := extractMessageDetails(qInner)
			quotedType = qDetails.msgType
			quotedText = strings.TrimSpace(qDetails.text)
			if quotedText == "" {
				quotedText = strings.TrimSpace(qDetails.caption)
			}
			quotedMime = qDetails.mimeType

			// 1) Try downloading directly from quoted protobuf (even if FileLength == 0)
			if isCommand && qDetails.downloadable != nil && (qDetails.sizeBytes == 0 || qDetails.sizeBytes <= maxStickerInputSize) {
				if id, _, _, err := m.downloadAndCache(qDetails.downloadable, qDetails.mimeType, qDetails.fileName); err == nil {
					quotedMediaID = id
					log.Printf("INFO: Quoted media downloaded directly (%s, mediaId=%s)", qDetails.msgType, id)
				} else {
					quotedErr = fmt.Sprintf("Unduhan media kutipan gagal (%v)", err)
					log.Printf("WARN: direct quoted media download failed (stanza=%s, type=%s): %v", quotedID, qDetails.msgType, err)
				}
			}
		}

		// 2) Fallback: lookup in persistent SQLite cache (fixes ViewOnce & self-chat where WA strips URL/DirectPath!)
		if quotedMediaID == "" && quotedID != "" {
			if cm, ok := m.getCachedMessage(quotedID); ok {
				if cm.MediaID != "" {
					if _, _, _, exists := m.GetCachedMedia(cm.MediaID); exists {
						quotedMediaID = cm.MediaID
						quotedErr = ""
						if quotedType == "" || quotedType == "TEXT" {
							quotedType = cm.MessageType
						}
						if quotedMime == "" {
							quotedMime = cm.MimeType
						}
						log.Printf("INFO: Quoted media resolved from cache (stanza=%s, type=%s, mediaId=%s)", quotedID, quotedType, quotedMediaID)
					}
				}
				if quotedText == "" {
					quotedText = strings.TrimSpace(cm.Text)
					if quotedText == "" {
						quotedText = strings.TrimSpace(cm.Caption)
					}
				}
			} else if isCommand {
				log.Printf("WARN: quoted stanza %s not found in cache for command %s", quotedID, cmdText)
			}
		}

		// 3) On-demand PDO resend when user explicitly replies .peek to an uncached/locked ViewOnce bubble
		isPeekCmd := isCommand && strings.HasPrefix(strings.ToLower(strings.TrimPrefix(cmdText, cfg.Prefix)), "peek")
		if isPeekCmd && quotedMediaID == "" && quotedID != "" && m.client.Store.ID != nil {
			participantJID := v.Info.Chat
			if pStr := strings.TrimSpace(details.ctxInfo.GetParticipant()); pStr != "" {
				if parsed, pErr := types.ParseJID(pStr); pErr == nil {
					participantJID = parsed
				}
			}
			m.recordRequestedVO(quotedID)
			reqCtx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
			reqMsg := m.client.BuildUnavailableMessageRequest(v.Info.Chat, participantJID, quotedID)
			_, pdoErr := m.client.SendPeerMessage(reqCtx, reqMsg)
			cancel()
			if pdoErr == nil {
				log.Printf("INFO: On-demand .peek PDO resend requested for stanza=%s", quotedID)
				for waitIdx := 0; waitIdx < 12; waitIdx++ {
					time.Sleep(450 * time.Millisecond)
					if cm, ok := m.getCachedMessage(quotedID); ok && cm.MediaID != "" {
						if _, _, _, exists := m.GetCachedMedia(cm.MediaID); exists {
							quotedMediaID = cm.MediaID
							quotedErr = ""
							if quotedType == "" || quotedType == "TEXT" {
								quotedType = cm.MessageType
							}
							if quotedMime == "" {
								quotedMime = cm.MimeType
							}
							log.Printf("INFO: On-demand .peek PDO resend succeeded (stanza=%s, mediaId=%s)", quotedID, quotedMediaID)
							break
						}
					}
				}
			}
		}
	}

	m.broadcast(OutgoingEvent{
		Type:              "message",
		MessageID:         v.Info.ID,
		ChatJID:           v.Info.Chat.String(),
		SenderJID:         v.Info.Sender.String(),
		SenderName:        senderName,
		SourceLabel:       sourceLabel,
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
		IsStatus:          isStatus,
		IsViewOnce:        false,
		IsFromMe:          v.Info.IsFromMe,
		MediaSizeBytes:    details.sizeBytes,
		MediaAvailable:    details.downloadable != nil || mediaID != "",
		SelfJID:           m.SelfJIDString(),
		Reason:            quotedErr,
		Timestamp:         now,
	})
}

func (m *Manager) markPendingVO(id string) {
	if id == "" {
		return
	}
	m.pendingVOMu.Lock()
	m.pendingVO[id] = true
	m.pendingVOMu.Unlock()
}

func (m *Manager) resolvePendingVO(id string) {
	if id == "" {
		return
	}
	m.pendingVOMu.Lock()
	delete(m.pendingVO, id)
	m.pendingVOMu.Unlock()
}

func (m *Manager) hasPendingVO(id string) bool {
	if id == "" {
		return false
	}
	m.pendingVOMu.Lock()
	exists := m.pendingVO[id]
	m.pendingVOMu.Unlock()
	return exists
}

func (m *Manager) consumePendingVO(id string) bool {
	if id == "" {
		return false
	}
	m.pendingVOMu.Lock()
	stillPending := m.pendingVO[id]
	delete(m.pendingVO, id)
	m.pendingVOMu.Unlock()
	return stillPending
}

func (m *Manager) recordRequestedVO(id string) {
	if id == "" {
		return
	}
	m.pendingVOMu.Lock()
	m.requestedVOIds[id] = time.Now()
	if len(m.requestedVOIds) > 200 {
		cutoff := time.Now().Add(-15 * time.Minute)
		for k, t := range m.requestedVOIds {
			if t.Before(cutoff) {
				delete(m.requestedVOIds, k)
			}
		}
	}
	m.pendingVOMu.Unlock()
}

func (m *Manager) consumeRequestedVO(id string) bool {
	if id == "" {
		return false
	}
	m.pendingVOMu.Lock()
	defer m.pendingVOMu.Unlock()
	t, ok := m.requestedVOIds[id]
	if ok {
		delete(m.requestedVOIds, id)
		return time.Since(t) <= 15*time.Minute
	}
	return false
}

func (m *Manager) resolveViewOnceDest(cfg BotConfig, originChat types.JID) string {
	target := strings.TrimSpace(cfg.ViewOnceTargetJid)
	if strings.EqualFold(target, "chat") && !originChat.IsEmpty() {
		return originChat.String()
	}
	if target == "" || strings.EqualFold(target, "owner") {
		return "self"
	}
	return target
}

func (m *Manager) handleUndecryptableMessage(v *events.UndecryptableMessage) {
	if v == nil {
		return
	}
	log.Printf("WARN: UndecryptableMessage (id=%s, unavail=%v, type=%s, fail=%v, chat=%s, sender=%s, isFromMe=%v)",
		v.Info.ID, v.IsUnavailable, v.UnavailableType, v.DecryptFailMode, v.Info.Chat, v.Info.Sender, v.Info.IsFromMe)

	if !v.IsUnavailable || v.UnavailableType != events.UnavailableTypeViewOnce {
		return
	}
	cfg := m.GetConfig()
	if !cfg.BotEnabled || !cfg.ViewOnceEnabled {
		return
	}

	m.recordRequestedVO(v.Info.ID)
	m.markPendingVO(v.Info.ID)

	// Request primary phone resend via WhatsApp Peer Data Operation (PDO) using SendPeerMessage (Al-Jin style)
	sendPDO := func() {
		if m.client.Store.ID == nil {
			return
		}
		reqCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		reqMsg := m.client.BuildUnavailableMessageRequest(v.Info.Chat, v.Info.Sender, v.Info.ID)
		_, err := m.client.SendPeerMessage(reqCtx, reqMsg)
		if err != nil {
			log.Printf("WARN: PDO BuildUnavailableMessageRequest SendPeerMessage failed (id=%s): %v", v.Info.ID, err)
		} else {
			log.Printf("INFO: Requested primary device PDO resend via SendPeerMessage for ViewOnce id=%s", v.Info.ID)
		}
	}
	sendPDO()

	// Poll up to 12s (with 1 retry at 2.5s) to catch primary phone PDO resend promptly into dispatchMessageEvent
	for i := 0; i < 24; i++ {
		time.Sleep(500 * time.Millisecond)
		if !m.hasPendingVO(v.Info.ID) {
			return
		}
		if i == 5 {
			sendPDO()
		}
	}
	if !m.consumePendingVO(v.Info.ID) {
		return
	}

	senderName := strings.TrimSpace(v.Info.PushName)
	if senderName == "" {
		senderName = v.Info.Sender.User
	}
	sourceLabel, isStatus := m.resolveSourceLabel(v.Info.Chat, v.Info.IsGroup)
	now := v.Info.Timestamp.UnixMilli()
	if now <= 0 {
		now = time.Now().UnixMilli()
	}

	target := m.resolveViewOnceDest(cfg, v.Info.Chat)
	forwardedAlert := false
	timeStr := formatWIB(now, "02 Jan 15:04:05")
	reason := "Server WA mengirim <unavailable type='view_once'/> pada sesi tertaut. Buka Koneksi WA -> pilih profil Safari (macOS), Chrome (Android), atau Windows -> Reset Sesi -> pairing ulang agar HP utama meneruskan media ViewOnce."

	if cfg.AutoPeekViewOnce && cfg.ViewOnceNotify {
		ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
		alert := fmt.Sprintf("[VIEWONCE]\nSumber: %s\nDari: %s (%s)\nWaktu: %s\nStatus: Terkunci oleh WhatsApp (<unavailable type='view_once'/>).\nTips: Gunakan profil Safari (macOS) / Chrome (Android) di Koneksi WA -> Reset Sesi -> pairing ulang, atau reply gelembung dg %speek.",
			sourceLabel, senderName, v.Info.Sender.User, timeStr, cfg.Prefix)
		if err := m.SendText(ctx, target, alert, ""); err == nil {
			forwardedAlert = true
		}
		cancel()
	}

	m.broadcast(OutgoingEvent{
		Type:             "view_once",
		MessageID:        v.Info.ID,
		ChatJID:          v.Info.Chat.String(),
		SenderJID:        v.Info.Sender.String(),
		SenderName:       senderName,
		SourceLabel:      sourceLabel,
		MessageType:      "VIEW_ONCE_LOCKED",
		IsGroup:          v.Info.IsGroup,
		IsStatus:         isStatus,
		IsViewOnce:       true,
		IsFromMe:         v.Info.IsFromMe,
		AlreadyForwarded: forwardedAlert,
		MediaAvailable:   false,
		Reason:           reason,
		SelfJID:          m.SelfJIDString(),
		Timestamp:        now,
	})
}

func (m *Manager) handleViewOnce(cfg BotConfig, v *events.Message, details extractedMedia, senderName, sourceLabel string, isStatus bool, now int64) {
	maxBytes := int64(cfg.ViewOnceMaxSizeMb) * 1024 * 1024
	if maxBytes <= 0 {
		maxBytes = 20 * 1024 * 1024
	}

	var mediaID, mediaPath string
	mediaSize := details.sizeBytes
	mediaAvail := details.downloadable != nil
	forwarded := false
	target := m.resolveViewOnceDest(cfg, v.Info.Chat)
	tsStr := formatWIB(now, "02 Jan 15:04:05")

	// Always try downloading ViewOnce media when SaveMedia or AutoPeek is enabled so .peek reply also recovers it later!
	if (cfg.AutoPeekViewOnce || cfg.ViewOnceSaveMedia) && details.downloadable != nil && (details.sizeBytes == 0 || details.sizeBytes <= maxBytes) {
		id, p, data, err := m.downloadAndCache(details.downloadable, details.mimeType, details.fileName)
		if err != nil {
			log.Printf("ERROR: ViewOnce download failed (id=%s, type=%s, err=%v)", v.Info.ID, details.msgType, err)
			if cfg.AutoPeekViewOnce && cfg.ViewOnceNotify {
				ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
				_ = m.SendText(ctx, target, fmt.Sprintf("[VIEWONCE]\nSumber: %s\nDari: %s (%s)\nTipe: %s\nWaktu: %s\nStatus: Gagal mengunduh media (%v)", sourceLabel, senderName, v.Info.Sender.User, details.msgType, tsStr, err), "")
				cancel()
				forwarded = true
			}
		} else {
			mediaID = id
			mediaPath = p
			mediaSize = int64(len(data))
			mediaAvail = true

			// Cache into SQLite so manual .peek reply works even hours later
			m.putCachedMessage(cachedMessage{
				MessageID:   v.Info.ID,
				ChatJID:     v.Info.Chat.String(),
				SenderJID:   v.Info.Sender.String(),
				SenderName:  senderName,
				SourceLabel: sourceLabel,
				MessageType: details.msgType,
				Text:        details.text,
				Caption:     details.caption,
				IsGroup:     v.Info.IsGroup,
				IsStatus:    isStatus,
				IsViewOnce:  true,
				IsFromMe:    v.Info.IsFromMe,
				MediaID:     mediaID,
				MediaPath:   mediaPath,
				MimeType:    details.mimeType,
				FileName:    details.fileName,
				SizeBytes:   mediaSize,
				Timestamp:   now,
			})

			if cfg.AutoPeekViewOnce {
				caption := fmt.Sprintf("[VIEWONCE]\nSumber: %s\nDari: %s (%s)\nTipe: %s\nWaktu: %s", sourceLabel, senderName, v.Info.Sender.User, details.msgType, tsStr)
				if strings.TrimSpace(details.caption) != "" {
					caption += "\nCaption: " + strings.TrimSpace(details.caption)
				}
				ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
				sentID, sendErr := m.SendMedia(ctx, target, data, details.mimeType, caption, details.fileName, "", nil)
				cancel()
				if sendErr != nil {
					log.Printf("ERROR: ViewOnce auto-forward media failed: %v", sendErr)
				} else {
					m.markForwardedVO(sentID)
					forwarded = true
					log.Printf("ViewOnce media (%s, %d bytes) forwarded to %s (sentID=%s)", details.msgType, len(data), target, sentID)
				}
			}
		}
	} else if cfg.AutoPeekViewOnce && cfg.ViewOnceNotify {
		ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
		reason := "Media tidak memiliki URL/DirectPath (terkunci/tidak tersedia di perangkat tertaut)."
		if details.sizeBytes > maxBytes {
			reason = fmt.Sprintf("Ukuran melebihi batas %d MB.", cfg.ViewOnceMaxSizeMb)
		}
		_ = m.SendText(ctx, target, fmt.Sprintf("[VIEWONCE]\nSumber: %s\nDari: %s (%s)\nTipe: %s\nWaktu: %s\nStatus: %s", sourceLabel, senderName, v.Info.Sender.User, details.msgType, tsStr, reason), "")
		cancel()
		forwarded = true
	}

	m.broadcast(OutgoingEvent{
		Type:             "view_once",
		MessageID:        v.Info.ID,
		ChatJID:          v.Info.Chat.String(),
		SenderJID:        v.Info.Sender.String(),
		SenderName:       senderName,
		SourceLabel:      sourceLabel,
		MessageType:      details.msgType,
		Text:             details.text,
		Caption:          details.caption,
		MediaID:          mediaID,
		MimeType:         details.mimeType,
		IsGroup:          v.Info.IsGroup,
		IsStatus:         isStatus,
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

	sourceLabel := cm.SourceLabel
	if sourceLabel == "" {
		sourceLabel, _ = m.resolveSourceLabel(v.Info.Chat, v.Info.IsGroup)
	}
	senderName := cm.SenderName
	if senderName == "" {
		senderName = strings.TrimSpace(v.Info.PushName)
	}
	if senderName == "" {
		senderName = v.Info.Sender.User
	}
	senderPhone := v.Info.Sender.User
	if cm.SenderJID != "" {
		if parsed, err := types.ParseJID(cm.SenderJID); err == nil && parsed.User != "" {
			senderPhone = parsed.User
		}
	}

	if found && !cm.IsFromMe {
		target := strings.TrimSpace(cfg.AntiDeleteTargetJid)
		if target == "" {
			target = "self"
		}
		sentTimeStr := formatWIB(cm.Timestamp, "02 Jan 15:04:05")
		delTimeStr := formatWIB(now, "15:04:05")

		summary := fmt.Sprintf("[ANTI-DELETE]\nSumber: %s\nDari: %s (%s)\nTipe: %s\nDikirim: %s\nDihapus: %s",
			sourceLabel, senderName, senderPhone, cm.MessageType, sentTimeStr, delTimeStr)
		if strings.TrimSpace(cm.Text) != "" {
			summary += "\nPesan: " + strings.TrimSpace(cm.Text)
		}
		if strings.TrimSpace(cm.Caption) != "" {
			summary += "\nCaption: " + strings.TrimSpace(cm.Caption)
		}

		ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
		if cm.MediaID != "" {
			if p, mime, fn, ok := m.GetCachedMedia(cm.MediaID); ok {
				if data, err := os.ReadFile(p); err == nil {
					if _, err := m.SendMedia(ctx, target, data, mime, summary, fn, "", nil); err == nil {
						forwarded = true
						log.Printf("Anti-Delete media (%s, source=%s) recovered & forwarded to %s", cm.MessageType, sourceLabel, target)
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
		Type:              "revoke",
		MessageID:         revokedID,
		ChatJID:           v.Info.Chat.String(),
		SenderJID:         v.Info.Sender.String(),
		SenderName:        senderName,
		SourceLabel:       sourceLabel,
		MessageType:       cm.MessageType,
		Text:              cm.Text,
		Caption:           cm.Caption,
		MediaID:           cm.MediaID,
		MimeType:          cm.MimeType,
		IsGroup:           v.Info.IsGroup || cm.IsGroup,
		IsStatus:          cm.IsStatus || v.Info.Chat.String() == "status@broadcast",
		IsFromMe:          v.Info.IsFromMe,
		AlreadyForwarded:  forwarded,
		MediaSizeBytes:    cm.SizeBytes,
		MediaAvailable:    cm.MediaID != "",
		SelfJID:           m.SelfJIDString(),
		OriginalTimestamp: cm.Timestamp,
		Timestamp:         now,
	})
}

func (m *Manager) handleMessageEdit(cfg BotConfig, v *events.Message, pm *waE2E.ProtocolMessage, now int64) {
	if pm == nil || pm.GetKey() == nil {
		return
	}
	editedID := pm.GetKey().GetID()
	if strings.TrimSpace(editedID) == "" {
		return
	}

	cm, found := m.getCachedMessage(editedID)
	if v.Info.IsFromMe || (found && cm.IsFromMe) {
		return
	}

	isStatus := cm.IsStatus || v.Info.Chat.String() == "status@broadcast"
	isGroup := v.Info.IsGroup || cm.IsGroup
	if !isStatus && isGroup && !cfg.AntiDeleteGroup {
		return
	}
	if !isStatus && !isGroup && !cfg.AntiDeletePrivate {
		return
	}

	editInner, _ := unwrapMessage(pm.GetEditedMessage())
	editDetails := extractMessageDetails(editInner)
	newText := strings.TrimSpace(editDetails.text)
	newCaption := strings.TrimSpace(editDetails.caption)
	newCombined := newText
	if newCombined == "" {
		newCombined = newCaption
	}

	oldText := strings.TrimSpace(cm.Text)
	oldCaption := strings.TrimSpace(cm.Caption)
	if oldText == newText && oldCaption == newCaption && newCombined == "" {
		return
	}

	sourceLabel := cm.SourceLabel
	if sourceLabel == "" {
		sourceLabel, _ = m.resolveSourceLabel(v.Info.Chat, isGroup)
	}
	senderName := cm.SenderName
	if senderName == "" {
		senderName = strings.TrimSpace(v.Info.PushName)
	}
	if senderName == "" {
		senderName = v.Info.Sender.User
	}
	senderPhone := v.Info.Sender.User
	if cm.SenderJID != "" {
		if parsed, err := types.ParseJID(cm.SenderJID); err == nil && parsed.User != "" {
			senderPhone = parsed.User
		}
	}

	msgType := cm.MessageType
	if msgType == "" {
		msgType = editDetails.msgType
	}
	if msgType == "" {
		msgType = "TEXT"
	}

	target := strings.TrimSpace(cfg.AntiEditTargetJid)
	if target == "" {
		target = strings.TrimSpace(cfg.AntiDeleteTargetJid)
	}
	if target == "" {
		target = "self"
	}

	origTs := cm.Timestamp
	if origTs <= 0 {
		origTs = now
	}
	sentTimeStr := formatWIB(origTs, "02 Jan 15:04:05")
	editTimeStr := formatWIB(now, "15:04:05")

	oldDisplay := oldText
	if oldDisplay == "" {
		oldDisplay = oldCaption
	}
	if oldDisplay == "" {
		oldDisplay = "(pesan asli tidak ada di cache)"
	}
	newDisplay := newCombined
	if newDisplay == "" {
		newDisplay = "(kosong)"
	}

	summary := fmt.Sprintf("[ANTI-EDIT]\nSumber: %s\nDari: %s (%s)\nTipe: %s\nDikirim: %s\nDiedit: %s\nPesan Asli: %s\nPesan Baru: %s",
		sourceLabel, senderName, senderPhone, msgType, sentTimeStr, editTimeStr, oldDisplay, newDisplay)

	forwarded := false
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	if err := m.SendText(ctx, target, summary, ""); err == nil {
		forwarded = true
		log.Printf("Anti-Edit (%s, source=%s) forwarded to %s", editedID, sourceLabel, target)
	} else {
		log.Printf("ERROR: Anti-Edit send text failed: %v", err)
	}
	cancel()

	// Update stored text in SQLite so consecutive edits keep showing the previous revision
	if m.cacheDB != nil && found {
		_, _ = m.cacheDB.Exec(`UPDATE ad_messages SET text_content = ?, caption = ? WHERE message_id = ?`, newText, newCaption, editedID)
	}

	m.broadcast(OutgoingEvent{
		Type:              "edit",
		MessageID:         editedID,
		ChatJID:           v.Info.Chat.String(),
		SenderJID:         v.Info.Sender.String(),
		SenderName:        senderName,
		SourceLabel:       sourceLabel,
		MessageType:       msgType,
		Text:              oldText,
		Caption:           oldCaption,
		QuotedText:        newCombined,
		MediaID:           cm.MediaID,
		MimeType:          cm.MimeType,
		IsGroup:           isGroup,
		IsStatus:          isStatus,
		IsFromMe:          v.Info.IsFromMe,
		AlreadyForwarded:  forwarded,
		MediaSizeBytes:    cm.SizeBytes,
		MediaAvailable:    cm.MediaID != "",
		SelfJID:           m.SelfJIDString(),
		OriginalTimestamp: origTs,
		Timestamp:         now,
	})
}

func (m *Manager) downloadAndCache(dl whatsmeow.DownloadableMessage, mimeType, fileName string) (string, string, []byte, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()

	data, err := m.client.Download(ctx, dl)
	if err != nil {
		return "", "", nil, err
	}
	if len(data) == 0 {
		return "", "", nil, fmt.Errorf("media kosong")
	}

	id := randomID(16)
	ext := extFromMime(mimeType)
	path := filepath.Join(m.cacheDir, id+ext)
	if err := os.WriteFile(path, data, 0o600); err != nil {
		return "", "", data, fmt.Errorf("simpan cache gagal: %w", err)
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

	return id, path, data, nil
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
	if m.cacheDB == nil {
		return
	}
	isGroup := 0
	if cm.IsGroup {
		isGroup = 1
	}
	isStatus := 0
	if cm.IsStatus {
		isStatus = 1
	}
	isVO := 0
	if cm.IsViewOnce {
		isVO = 1
	}
	isFromMe := 0
	if cm.IsFromMe {
		isFromMe = 1
	}
	_, err := m.cacheDB.Exec(`
		INSERT OR REPLACE INTO ad_messages
		(message_id, chat_jid, sender_jid, sender_name, source_label, message_type, text_content, caption,
		 is_group, is_status, is_view_once, is_from_me, media_id, media_path, mime_type, file_name, size_bytes, timestamp)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	`, cm.MessageID, cm.ChatJID, cm.SenderJID, cm.SenderName, cm.SourceLabel, cm.MessageType, cm.Text, cm.Caption,
		isGroup, isStatus, isVO, isFromMe, cm.MediaID, cm.MediaPath, cm.MimeType, cm.FileName, cm.SizeBytes, cm.Timestamp)
	if err != nil {
		log.Printf("WARN: insert ad_messages failed: %v", err)
	}
	// Keep row count bounded
	_, _ = m.cacheDB.Exec(`
		DELETE FROM ad_messages WHERE message_id NOT IN (
			SELECT message_id FROM ad_messages ORDER BY timestamp DESC LIMIT ?
		)
	`, maxCachedMessages)
}

func (m *Manager) getCachedMessage(id string) (cachedMessage, bool) {
	if m.cacheDB == nil || strings.TrimSpace(id) == "" {
		return cachedMessage{}, false
	}
	var cm cachedMessage
	var isGroup, isStatus, isVO, isFromMe int
	err := m.cacheDB.QueryRow(`
		SELECT message_id, chat_jid, sender_jid, sender_name, source_label, message_type, text_content, caption,
		       is_group, is_status, COALESCE(is_view_once, 0), is_from_me, media_id, media_path, mime_type, file_name, size_bytes, timestamp
		FROM ad_messages WHERE message_id = ? LIMIT 1
	`, id).Scan(
		&cm.MessageID, &cm.ChatJID, &cm.SenderJID, &cm.SenderName, &cm.SourceLabel, &cm.MessageType,
		&cm.Text, &cm.Caption, &isGroup, &isStatus, &isVO, &isFromMe, &cm.MediaID, &cm.MediaPath,
		&cm.MimeType, &cm.FileName, &cm.SizeBytes, &cm.Timestamp,
	)
	if err != nil {
		return cachedMessage{}, false
	}
	cm.IsGroup = isGroup != 0
	cm.IsStatus = isStatus != 0
	cm.IsViewOnce = isVO != 0
	cm.IsFromMe = isFromMe != 0
	return cm, true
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
	case strings.Contains(lower, "m4a"):
		return ".m4a"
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
	if m.cacheDB != nil {
		_ = m.cacheDB.Close()
	}
	_ = m.container.Close()
}
