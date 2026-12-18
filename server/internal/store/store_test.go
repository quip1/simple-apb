// SPDX-License-Identifier: AGPL-3.0-or-later

package store

import (
	"context"
	"path/filepath"
	"sync"
	"testing"
)

// Many concurrent writers must never see "database is locked".
func TestConcurrentWrites(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "db.sqlite"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	u, err := st.CreateUser(ctx, "a", "h", false)
	if err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	errs := make(chan error, 400)
	for i := range 400 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			errs <- st.ApplySync(ctx, u.ID, []Progress{{BookID: "b", PositionMS: int64(i), UpdatedAt: int64(i + 1)}}, nil)
			if _, err := st.ListProgress(ctx, u.ID); err != nil {
				errs <- err
			}
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		if err != nil {
			t.Fatal(err)
		}
	}
	ps, _ := st.ListProgress(ctx, u.ID)
	if len(ps) != 1 || ps[0].PositionMS != 399 {
		t.Fatalf("newest did not win: %+v", ps)
	}
}

// Reopening an existing database is a no-op; a newer schema is refused.
func TestReopen(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "db.sqlite")
	for range 2 {
		st, err := Open(ctx, path)
		if err != nil {
			t.Fatal(err)
		}
		st.Close()
	}
	st, _ := Open(ctx, path)
	_, _ = st.w.Exec("PRAGMA user_version = 99")
	st.Close()
	if _, err := Open(ctx, path); err == nil {
		t.Fatal("opened a database from a newer server")
	}
}

func TestBackup(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	st, _ := Open(ctx, filepath.Join(dir, "db.sqlite"))
	defer st.Close()
	if _, err := st.CreateUser(ctx, "a", "h", true); err != nil {
		t.Fatal(err)
	}
	if err := st.Backup(ctx, filepath.Join(dir, "copy.db")); err != nil {
		t.Fatal(err)
	}
	cp, err := Open(ctx, filepath.Join(dir, "copy.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer cp.Close()
	if n, _ := cp.CountUsers(ctx); n != 1 {
		t.Fatal("backup is missing data")
	}
}
