// SPDX-License-Identifier: AGPL-3.0-or-later

// Package testaudio makes small real audio files with ffmpeg for tests.
package testaudio

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

// Need skips the test when ffmpeg isn't installed.
func Need(t testing.TB) {
	t.Helper()
	for _, bin := range []string{"ffmpeg", "ffprobe"} {
		if _, err := exec.LookPath(bin); err != nil {
			t.Skipf("%s not installed", bin)
		}
	}
}

// File writes a silent audio file of secs seconds with the given tags.
// The format follows the extension (.mp3, .m4b, ...). chapters, if any,
// are titles of equal-length chapters. cover adds an embedded picture.
func File(t testing.TB, path string, secs int, tags map[string]string, chapters []string, cover bool) {
	t.Helper()
	Need(t)
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	args := []string{"-v", "error", "-y", "-f", "lavfi", "-i", fmt.Sprintf("anullsrc=r=22050:cl=mono:d=%d", secs)}
	inputs := 1
	if len(chapters) > 0 {
		meta := filepath.Join(t.TempDir(), "meta.txt")
		var b strings.Builder
		b.WriteString(";FFMETADATA1\n")
		per := secs * 1000 / len(chapters)
		for i, c := range chapters {
			fmt.Fprintf(&b, "[CHAPTER]\nTIMEBASE=1/1000\nSTART=%d\nEND=%d\ntitle=%s\n", i*per, (i+1)*per, c)
		}
		if err := os.WriteFile(meta, []byte(b.String()), 0o644); err != nil {
			t.Fatal(err)
		}
		args = append(args, "-i", meta)
		inputs++
	}
	if cover {
		img := filepath.Join(t.TempDir(), "cover.jpg")
		if out, err := exec.Command("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "color=c=green:s=64x64",
			"-frames:v", "1", img).CombinedOutput(); err != nil {
			t.Fatalf("make cover: %v\n%s", err, out)
		}
		args = append(args, "-i", img)
		inputs++
	}
	args = append(args, "-map", "0:a")
	if len(chapters) > 0 {
		args = append(args, "-map_chapters", "1")
	}
	if cover {
		args = append(args, "-map", fmt.Sprintf("%d:v", inputs-1), "-c:v", "mjpeg", "-disposition:v", "attached_pic")
	}
	ext := strings.ToLower(filepath.Ext(path))
	switch ext {
	case ".m4b", ".m4a":
		args = append(args, "-c:a", "aac", "-b:a", "32k", "-f", "mp4")
	default:
		args = append(args, "-c:a", "libmp3lame", "-b:a", "32k", "-id3v2_version", "3")
	}
	for k, v := range tags {
		args = append(args, "-metadata", k+"="+v)
	}
	args = append(args, path)
	out, err := exec.Command("ffmpeg", args...).CombinedOutput()
	if err != nil {
		t.Fatalf("ffmpeg %v: %v\n%s", args, err, out)
	}
}

// VBRNoHeader writes an MP3 that ffprobe can only guess the length of:
// quiet then loud (so the bitrate climbs) and no Xing header. secs is the
// true length; ffprobe's guess comes out much longer.
func VBRNoHeader(t testing.TB, path string, secs int) {
	t.Helper()
	Need(t)
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	half := secs / 2
	out, err := exec.Command("ffmpeg", "-v", "error", "-y",
		"-f", "lavfi", "-i", fmt.Sprintf("anullsrc=r=44100:cl=mono:d=%d", half),
		"-f", "lavfi", "-i", fmt.Sprintf("anoisesrc=r=44100:a=0.5:d=%d", secs-half),
		"-filter_complex", "[0][1]concat=n=2:v=0:a=1",
		"-c:a", "libmp3lame", "-q:a", "2", "-write_xing", "0", path).CombinedOutput()
	if err != nil {
		t.Fatalf("make VBR mp3: %v\n%s", err, out)
	}
}
