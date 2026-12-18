// SPDX-License-Identifier: AGPL-3.0-or-later

package library

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"math"
	"os/exec"
	"strconv"
	"strings"
	"time"
)

// probe is what ffprobe tells us about one audio file.
type probe struct {
	DurationMS int64
	Tags       map[string]string // lower-case keys
	Chapters   []probeChapter
	HasCover   bool
	HasAudio   bool
}

type probeChapter struct {
	Title   string
	StartMS int64
	EndMS   int64
}

type ffprobeOut struct {
	Format struct {
		Duration string            `json:"duration"`
		Tags     map[string]string `json:"tags"`
	} `json:"format"`
	Streams []struct {
		CodecType   string            `json:"codec_type"`
		Duration    string            `json:"duration"`
		Disposition map[string]int    `json:"disposition"`
		Tags        map[string]string `json:"tags"`
	} `json:"streams"`
	Chapters []struct {
		StartTime string            `json:"start_time"`
		EndTime   string            `json:"end_time"`
		Tags      map[string]string `json:"tags"`
	} `json:"chapters"`
}

func secondsToMS(s string) int64 {
	f, err := strconv.ParseFloat(strings.TrimSpace(s), 64)
	if err != nil || math.IsNaN(f) || math.IsInf(f, 0) || f < 0 {
		return 0
	}
	return int64(math.Round(f * 1000))
}

// probeFile runs ffprobe on one file. It gives up after a minute so a
// damaged file can't stall a scan.
func probeFile(ctx context.Context, ffprobe, path string) (probe, error) {
	ctx, cancel := context.WithTimeout(ctx, time.Minute)
	defer cancel()
	cmd := exec.CommandContext(ctx, ffprobe, "-v", "error", "-print_format", "json",
		"-show_format", "-show_streams", "-show_chapters", "--", path)
	var stdout, stderr bytes.Buffer
	cmd.Stdout, cmd.Stderr = &stdout, &stderr
	if err := cmd.Run(); err != nil {
		return probe{}, fmt.Errorf("ffprobe %s: %w: %s", path, err, strings.TrimSpace(firstLine(stderr.String())))
	}
	return parseProbe(stdout.Bytes())
}

func parseProbe(data []byte) (probe, error) {
	var out ffprobeOut
	if err := json.Unmarshal(data, &out); err != nil {
		return probe{}, fmt.Errorf("read ffprobe output: %w", err)
	}
	p := probe{Tags: map[string]string{}, DurationMS: secondsToMS(out.Format.Duration)}
	for k, v := range out.Format.Tags {
		p.Tags[strings.ToLower(k)] = strings.TrimSpace(v)
	}
	for _, s := range out.Streams {
		switch {
		case s.CodecType == "audio":
			p.HasAudio = true
			if p.DurationMS == 0 {
				p.DurationMS = secondsToMS(s.Duration)
			}
			// Ogg/Opus keep their tags on the stream, not the container.
			for k, v := range s.Tags {
				if _, ok := p.Tags[strings.ToLower(k)]; !ok {
					p.Tags[strings.ToLower(k)] = strings.TrimSpace(v)
				}
			}
		case s.CodecType == "video" && s.Disposition["attached_pic"] == 1:
			p.HasCover = true
		}
	}
	for i, c := range out.Chapters {
		title := strings.TrimSpace(c.Tags["title"])
		if title == "" {
			title = fmt.Sprintf("Chapter %d", i+1)
		}
		p.Chapters = append(p.Chapters, probeChapter{Title: title, StartMS: secondsToMS(c.StartTime), EndMS: secondsToMS(c.EndTime)})
	}
	return p, nil
}

func firstLine(s string) string {
	if i := strings.IndexByte(s, '\n'); i >= 0 {
		return s[:i]
	}
	return s
}

// extractCover pulls the embedded picture out of an audio file as JPEG.
func extractCover(ctx context.Context, ffmpeg, path string) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, time.Minute)
	defer cancel()
	cmd := exec.CommandContext(ctx, ffmpeg, "-v", "error", "-nostdin", "-i", path,
		"-map", "0:v:0", "-frames:v", "1", "-vf", "scale='min(1200,iw)':-2",
		"-c:v", "mjpeg", "-q:v", "3", "-f", "image2pipe", "pipe:1")
	var stdout, stderr bytes.Buffer
	cmd.Stdout, cmd.Stderr = &stdout, &stderr
	if err := cmd.Run(); err != nil {
		return nil, fmt.Errorf("extract cover from %s: %w: %s", path, err, firstLine(stderr.String()))
	}
	if stdout.Len() == 0 {
		return nil, fmt.Errorf("extract cover from %s: no image", path)
	}
	return stdout.Bytes(), nil
}
