package media

import (
	"fmt"
	"os"
	"os/exec"
	"strconv"
)

const MaxStickerBytes = 1048576

// EncodeAnimatedWebPAdaptive encodes video sequentially via FFmpeg (no nearest-keyframe jumping)
// stepping down FPS -> resolution -> quality until <= 1 MB.
func EncodeAnimatedWebPAdaptive(inputPath, outputPath string, maxDurationSec int) error {
	plans := []struct {
		fps     int
		size    int
		quality int
	}{
		{15, 512, 72},
		{12, 512, 65},
		{10, 448, 60},
		{8, 384, 52},
		{6, 320, 42},
	}
	for _, p := range plans {
		filter := fmt.Sprintf(
			"fps=%d,scale=%d:%d:force_original_aspect_ratio=decrease,pad=%d:%d:(ow-iw)/2:(oh-ih)/2:color=0x00000000",
			p.fps, p.size, p.size, p.size, p.size,
		)
		cmd := exec.Command(
			"ffmpeg", "-y",
			"-i", inputPath,
			"-t", strconv.Itoa(maxDurationSec),
			"-vf", filter,
			"-vsync", "cfr",
			"-vcodec", "libwebp",
			"-lossless", "0",
			"-compression_level", "6",
			"-q:v", strconv.Itoa(p.quality),
			"-loop", "0",
			"-an",
			outputPath,
		)
		if err := cmd.Run(); err != nil {
			continue
		}
		info, err := os.Stat(outputPath)
		if err == nil && info.Size() <= MaxStickerBytes {
			return nil
		}
	}
	return fmt.Errorf("could not encode animated WebP under 1 MB with acceptable smoothness")
}
