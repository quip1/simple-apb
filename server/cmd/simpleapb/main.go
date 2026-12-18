// SPDX-License-Identifier: AGPL-3.0-or-later

// Command simpleapb is the Simple APB server and its admin tool.
package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"

	"golang.org/x/term"

	"github.com/quip1/simple-apb/server/internal/api"
	"github.com/quip1/simple-apb/server/internal/auth"
	"github.com/quip1/simple-apb/server/internal/fsutil"
	"github.com/quip1/simple-apb/server/internal/legacy"
	"github.com/quip1/simple-apb/server/internal/library"
	"github.com/quip1/simple-apb/server/internal/metadata"
	"github.com/quip1/simple-apb/server/internal/store"
)

// version is set at build time with -ldflags "-X main.version=...".
var version = "0.7.0-dev"

const usage = `Simple APB server %s

Usage:
  simpleapb [serve]                  run the server
  simpleapb user add NAME [--admin]  create an account (asks for the password)
  simpleapb user passwd NAME         set a new password (signs the account out everywhere)
  simpleapb user admin NAME on|off   grant or remove admin rights
  simpleapb user rm NAME             delete an account with its places and bookmarks
  simpleapb user list                list accounts
  simpleapb scan                     scan the library now and wait for it to finish
  simpleapb lookup --again           look every book up online again (fill-only)
  simpleapb backup FILE              write a consistent copy of the database
  simpleapb import-legacy OLD.db     bring accounts, places and bookmarks over from Simple APB 0.6
  simpleapb version

Settings (environment variables):
  SIMPLEAPB_LIBRARY        the audiobook folder (default /library)
  SIMPLEAPB_DATA           where the database, covers and backups live (default /data)
  SIMPLEAPB_LEGACY_DB      a 0.6 database to bring over on first start (default /config/simpleapb.db)
  SIMPLEAPB_ADDR           listen address (default :8080)
  SIMPLEAPB_SCAN_INTERVAL  how often to rescan, e.g. 30m; 0 turns it off (default 30m)
  SIMPLEAPB_METADATA       online lookups: on or off (default on)
  SIMPLEAPB_AUDIBLE_REGION Audible catalog to search: us, uk, ca, au, de, fr, ... (default us)
  SIMPLEAPB_ADMIN_USERNAME, SIMPLEAPB_ADMIN_PASSWORD
                           create this admin on first start, if there are no accounts
  SIMPLEAPB_PASSWORD       password for "user add" and "user passwd" (else asked for)
  SIMPLEAPB_LOG            debug, info, warn or error (default info)
`

type config struct {
	Library, Data, Addr      string
	ScanInterval             time.Duration
	Metadata                 bool
	AudibleRegion            string
	AdminUser, AdminPassword string
	LegacyDB                 string // a 0.6 database to bring over on first start
}

// Where 0.6's Docker image kept its database.
const legacyDefault = "/config/simpleapb.db"

// defaultData is the data folder when SIMPLEAPB_DATA isn't set: /data, or,
// in a 0.6 container that updated itself (its compose file mounts /config,
// not /data, so /data has no database), a folder beside the old database on
// that same volume, so 0.7's data is kept too. The old database is only read.
func defaultData(legacyDB string) string { return chooseData("/data", legacyDB) }

func chooseData(data, legacyDB string) string {
	if _, err := os.Stat(filepath.Join(data, "simpleapb.db")); err != nil {
		if _, err := os.Stat(legacyDB); err == nil {
			return filepath.Join(filepath.Dir(legacyDB), "simpleapb-0.7")
		}
	}
	return data
}

func env(key, def string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return def
}

func loadConfig() (config, error) {
	c := config{
		Library:       env("SIMPLEAPB_LIBRARY", "/library"),
		Data:          env("SIMPLEAPB_DATA", defaultData(env("SIMPLEAPB_LEGACY_DB", legacyDefault))),
		Addr:          env("SIMPLEAPB_ADDR", ":8080"),
		AudibleRegion: strings.ToLower(env("SIMPLEAPB_AUDIBLE_REGION", "us")),
		AdminUser:     os.Getenv("SIMPLEAPB_ADMIN_USERNAME"),
		AdminPassword: os.Getenv("SIMPLEAPB_ADMIN_PASSWORD"),
		// Where 0.6's Docker image kept its database. A 0.6 install that
		// updated itself to 0.7 still mounts it there.
		LegacyDB: env("SIMPLEAPB_LEGACY_DB", legacyDefault),
	}
	iv := env("SIMPLEAPB_SCAN_INTERVAL", "30m")
	if iv == "0" {
		c.ScanInterval = 0
	} else {
		d, err := time.ParseDuration(iv)
		if err != nil || d < time.Minute {
			return c, fmt.Errorf("SIMPLEAPB_SCAN_INTERVAL must be 0 or a duration of at least 1m, like 30m (got %q)", iv)
		}
		c.ScanInterval = d
	}
	switch strings.ToLower(env("SIMPLEAPB_METADATA", "on")) {
	case "on", "true", "1", "yes":
		c.Metadata = true
	case "off", "false", "0", "no":
	default:
		return c, errors.New("SIMPLEAPB_METADATA must be on or off")
	}
	return c, nil
}

func newLogger() *slog.Logger {
	level := slog.LevelInfo
	_ = level.UnmarshalText([]byte(env("SIMPLEAPB_LOG", "info")))
	return slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: level}))
}

func main() {
	if err := run(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, "error:", err)
		os.Exit(1)
	}
}

func run(args []string) error {
	cmd := "serve"
	if len(args) > 0 {
		cmd, args = args[0], args[1:]
	}
	switch cmd {
	case "version", "--version":
		fmt.Println(version)
		return nil
	case "help", "-h", "--help":
		fmt.Printf(usage, version)
		return nil
	}
	cfg, err := loadConfig()
	if err != nil {
		return err
	}
	log := newLogger()
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	if err := os.MkdirAll(cfg.Data, 0o755); err != nil {
		return fmt.Errorf("data folder: %w", err)
	}
	st, err := store.Open(ctx, filepath.Join(cfg.Data, "simpleapb.db"))
	if err != nil {
		return err
	}
	defer st.Close()

	switch cmd {
	case "serve":
		return serve(ctx, cfg, st, log)
	case "user":
		return userCmd(ctx, st, args)
	case "scan":
		sc, err := newScanner(cfg, st, log)
		if err != nil {
			return err
		}
		return sc.Scan(ctx)
	case "lookup":
		if len(args) != 1 || args[0] != "--again" {
			return errors.New("usage: simpleapb lookup --again")
		}
		if err := st.ResetMetadataChecks(ctx); err != nil {
			return err
		}
		fmt.Println("Every book will be looked up again on the next scan.")
		return nil
	case "backup":
		if len(args) != 1 {
			return errors.New("usage: simpleapb backup FILE")
		}
		return st.Backup(ctx, args[0])
	case "import-legacy":
		if len(args) != 1 {
			return errors.New("usage: simpleapb import-legacy OLD.db")
		}
		rep, err := legacy.Import(ctx, args[0], st)
		if err != nil {
			return err
		}
		fmt.Print(rep)
		return nil
	default:
		return fmt.Errorf("unknown command %q; run simpleapb help", cmd)
	}
}

func newScanner(cfg config, st *store.Store, log *slog.Logger) (*library.Scanner, error) {
	ffprobe, err := exec.LookPath("ffprobe")
	if err != nil {
		return nil, errors.New("ffprobe was not found: install ffmpeg")
	}
	ffmpeg, err := exec.LookPath("ffmpeg")
	if err != nil {
		return nil, errors.New("ffmpeg was not found: install ffmpeg")
	}
	sc := &library.Scanner{
		Store: st, Root: cfg.Library, CoverDir: filepath.Join(cfg.Data, "covers"),
		FFprobe: ffprobe, FFmpeg: ffmpeg, Log: log, Settle: time.Minute, Workers: 4,
	}
	if cfg.Metadata {
		aud, err := metadata.AudibleRegion(cfg.AudibleRegion)
		if err != nil {
			return nil, err
		}
		sc.Providers = []metadata.Provider{aud, &metadata.GoogleBooks{BaseURL: "https://www.googleapis.com"}}
	}
	return sc, nil
}

// legacyToImport says whether this is the first start of a server that has
// a 0.6 database to bring over: no accounts yet, and the old file is there.
func legacyToImport(ctx context.Context, cfg config, st *store.Store, log *slog.Logger) bool {
	if cfg.LegacyDB == "" {
		return false
	}
	if _, err := os.Stat(cfg.LegacyDB); err != nil {
		return false
	}
	n, err := st.CountUsers(ctx)
	if err != nil || n > 0 {
		return false
	}
	log.Info("found a Simple APB 0.6 database; bringing its accounts, places and bookmarks over", "path", cfg.LegacyDB)
	return true
}

func importLegacy(ctx context.Context, cfg config, st *store.Store, log *slog.Logger) {
	rep, err := legacy.Import(ctx, cfg.LegacyDB, st)
	if err != nil {
		log.Error("importing the 0.6 database failed; run simpleapb import-legacy by hand (docs/SELF-HOSTING.md)", "err", err)
		return
	}
	log.Info("0.6 import", "report", strings.TrimSpace(rep.String()))
}

func serve(ctx context.Context, cfg config, st *store.Store, log *slog.Logger) error {
	sc, err := newScanner(cfg, st, log)
	if err != nil {
		return err
	}
	// A 0.6 install that updated itself: bring its accounts over now, so
	// people can sign in at once, and again after the first scan, when there
	// are books to attach places and bookmarks to (importing twice is safe).
	fromLegacy := legacyToImport(ctx, cfg, st, log)
	if fromLegacy {
		importLegacy(ctx, cfg, st, log)
	}
	if err := firstAdmin(ctx, cfg, st, log); err != nil {
		return err
	}

	// One goroutine owns scanning: the timer and the admin endpoint both
	// just ask it to run.
	kick := make(chan struct{}, 1)
	scanNow := func() error {
		if sc.Status().Running {
			return library.ErrBusy
		}
		select {
		case kick <- struct{}{}:
		default:
		}
		return nil
	}
	go func() {
		var tick <-chan time.Time
		if cfg.ScanInterval > 0 {
			t := time.NewTicker(cfg.ScanInterval)
			defer t.Stop()
			tick = t.C
		}
		for {
			if err := sc.Scan(ctx); err != nil && !errors.Is(err, context.Canceled) {
				log.Error("scan failed", "err", err)
			}
			if fromLegacy {
				fromLegacy = false
				importLegacy(ctx, cfg, st, log)
			}
			select {
			case <-ctx.Done():
				return
			case <-tick:
			case <-kick:
			}
		}
	}()
	go maintenance(ctx, cfg, st, log)

	srv := &http.Server{
		Addr: cfg.Addr,
		Handler: (&api.Server{
			Store: st, Scanner: sc, Limiter: auth.NewLimiter(5, 15*time.Minute),
			Log: log, Version: version, ScanNow: scanNow,
		}).Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       2 * time.Minute,
		// No write timeout: a slow phone may take an hour to download a book.
	}
	errc := make(chan error, 1)
	go func() {
		log.Info("Simple APB is listening", "addr", cfg.Addr, "version", version, "library", cfg.Library)
		errc <- srv.ListenAndServe()
	}()
	select {
	case err := <-errc:
		return fmt.Errorf("listen: %w", err)
	case <-ctx.Done():
	}
	log.Info("shutting down")
	shut, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return srv.Shutdown(shut)
}

func firstAdmin(ctx context.Context, cfg config, st *store.Store, log *slog.Logger) error {
	n, err := st.CountUsers(ctx)
	if err != nil || n > 0 {
		return err
	}
	if cfg.AdminUser == "" || cfg.AdminPassword == "" {
		log.Warn("there are no accounts yet: create one with `simpleapb user add NAME --admin` " +
			"(in Docker: docker compose exec simpleapb simpleapb user add NAME --admin), " +
			"or set SIMPLEAPB_ADMIN_USERNAME and SIMPLEAPB_ADMIN_PASSWORD")
		return nil
	}
	if err := auth.CheckPassword(cfg.AdminPassword); err != nil {
		return fmt.Errorf("SIMPLEAPB_ADMIN_PASSWORD: %w", err)
	}
	hash, err := auth.HashPassword(cfg.AdminPassword)
	if err != nil {
		return err
	}
	if _, err := st.CreateUser(ctx, cfg.AdminUser, hash, true); err != nil {
		return err
	}
	log.Info("created the first admin account", "username", cfg.AdminUser)
	return nil
}

// maintenance takes a daily backup (keeping a week of them) and forgets old
// bookmark deletions.
func maintenance(ctx context.Context, cfg config, st *store.Store, log *slog.Logger) {
	dir := filepath.Join(cfg.Data, "backups")
	for {
		name := filepath.Join(dir, "simpleapb-"+time.Now().Format("2006-01-02")+".db")
		if _, err := os.Stat(name); errors.Is(err, os.ErrNotExist) {
			if err := backup(ctx, st, dir, name); err != nil {
				log.Error("daily backup failed", "err", err)
			} else {
				log.Info("daily backup written", "file", name)
			}
		}
		if err := st.PruneTombstones(ctx, time.Now().AddDate(0, 0, -180).UnixMilli()); err != nil {
			log.Error("pruning old bookmark deletions failed", "err", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(time.Hour):
		}
	}
}

func backup(ctx context.Context, st *store.Store, dir, name string) error {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	tmp := name + ".tmp"
	_ = os.Remove(tmp)
	if err := st.Backup(ctx, tmp); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	if err := os.Rename(tmp, name); err != nil {
		return err
	}
	if err := fsutil.SyncDir(dir); err != nil {
		return err
	}
	old, _ := filepath.Glob(filepath.Join(dir, "simpleapb-*.db"))
	sort.Strings(old)
	for len(old) > 7 {
		_ = os.Remove(old[0])
		old = old[1:]
	}
	return nil
}

func readPassword(prompt string) (string, error) {
	if pw := os.Getenv("SIMPLEAPB_PASSWORD"); pw != "" {
		return pw, nil
	}
	if term.IsTerminal(int(os.Stdin.Fd())) {
		fmt.Fprint(os.Stderr, prompt)
		b, err := term.ReadPassword(int(os.Stdin.Fd()))
		fmt.Fprintln(os.Stderr)
		if err != nil {
			return "", err
		}
		fmt.Fprint(os.Stderr, "Again: ")
		b2, err := term.ReadPassword(int(os.Stdin.Fd()))
		fmt.Fprintln(os.Stderr)
		if err != nil {
			return "", err
		}
		if string(b) != string(b2) {
			return "", errors.New("the passwords don't match")
		}
		return string(b), nil
	}
	line, err := bufio.NewReader(os.Stdin).ReadString('\n')
	if err != nil && line == "" {
		return "", errors.New("no password given: type it, pipe it in, or set SIMPLEAPB_PASSWORD")
	}
	return strings.TrimRight(line, "\r\n"), nil
}

func userCmd(ctx context.Context, st *store.Store, args []string) error {
	if len(args) == 0 {
		return errors.New("usage: simpleapb user add|passwd|admin|rm|list")
	}
	sub, args := args[0], args[1:]
	if sub == "list" {
		users, err := st.ListUsers(ctx)
		if err != nil {
			return err
		}
		for _, u := range users {
			role := ""
			if u.IsAdmin {
				role = " (admin)"
			}
			fmt.Printf("%s%s\n", u.Username, role)
		}
		return nil
	}
	if len(args) == 0 {
		return fmt.Errorf("usage: simpleapb user %s NAME", sub)
	}
	name := args[0]
	switch sub {
	case "add":
		admin := len(args) > 1 && args[1] == "--admin"
		pw, err := readPassword("Password for " + name + ": ")
		if err != nil {
			return err
		}
		if err := auth.CheckPassword(pw); err != nil {
			return err
		}
		hash, err := auth.HashPassword(pw)
		if err != nil {
			return err
		}
		if _, err := st.CreateUser(ctx, name, hash, admin); err != nil {
			return err
		}
		fmt.Printf("Created %s.\n", name)
	case "passwd":
		u, err := st.UserByName(ctx, name)
		if err != nil {
			return fmt.Errorf("%s: %w", name, err)
		}
		pw, err := readPassword("New password for " + name + ": ")
		if err != nil {
			return err
		}
		if err := auth.CheckPassword(pw); err != nil {
			return err
		}
		hash, err := auth.HashPassword(pw)
		if err != nil {
			return err
		}
		if err := st.SetPassword(ctx, u.ID, hash, ""); err != nil {
			return err
		}
		fmt.Printf("Password changed; %s is signed out everywhere.\n", name)
	case "admin":
		if len(args) != 2 || (args[1] != "on" && args[1] != "off") {
			return errors.New("usage: simpleapb user admin NAME on|off")
		}
		u, err := st.UserByName(ctx, name)
		if err != nil {
			return fmt.Errorf("%s: %w", name, err)
		}
		return st.SetAdmin(ctx, u.ID, args[1] == "on")
	case "rm":
		u, err := st.UserByName(ctx, name)
		if err != nil {
			return fmt.Errorf("%s: %w", name, err)
		}
		if err := st.DeleteUser(ctx, u.ID); err != nil {
			return err
		}
		fmt.Printf("Deleted %s (id %s).\n", name, strconv.FormatInt(u.ID, 10))
	default:
		return fmt.Errorf("unknown user command %q", sub)
	}
	return nil
}
