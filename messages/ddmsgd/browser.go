package main

import (
	"database/sql"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"

	_ "modernc.org/sqlite"
)

// Google account pairing needs the cookies of a signed-in messages.google.com session.
// Google blocks its sign-in page in Android WebViews, so the user signs in with Etherium
// (DeskDroid's Firefox) on the desktop instead, and ddmsgd reads the cookies from
// Etherium's profile, which lives in the same app storage.

// googleCookiesFromFirefox returns the google.com cookies of the most recently used
// Firefox profile under home that has a signed-in Google session.
func googleCookiesFromFirefox(home string) (map[string]string, error) {
	var dbs []string
	for _, pat := range []string{".mozilla/firefox/*/cookies.sqlite", ".config/mozilla/firefox/*/cookies.sqlite", ".etherium/*/cookies.sqlite"} {
		m, _ := filepath.Glob(filepath.Join(home, pat))
		dbs = append(dbs, m...)
	}
	if len(dbs) == 0 {
		return nil, errors.New("Etherium hasn't been opened yet: open it on the desktop and sign in at messages.google.com")
	}
	sort.Slice(dbs, func(i, j int) bool { return modTime(dbs[i]) > modTime(dbs[j]) })
	for _, db := range dbs {
		c, err := readGoogleCookies(db)
		if err == nil && c["SAPISID"] != "" {
			return c, nil
		}
	}
	return nil, errors.New("no Google sign-in found in Etherium: sign in at messages.google.com first")
}

func modTime(p string) int64 {
	st, err := os.Stat(p)
	if err != nil {
		return 0
	}
	return st.ModTime().UnixNano()
}

// readGoogleCookies copies the database (and its write-ahead log, where Firefox keeps
// fresh cookies) so a running Etherium's lock doesn't get in the way.
func readGoogleCookies(path string) (map[string]string, error) {
	tmp, err := os.MkdirTemp("", "ddmsgd-cookies")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(tmp)
	dst := filepath.Join(tmp, "cookies.sqlite")
	if err := copyFile(path, dst); err != nil {
		return nil, err
	}
	_ = copyFile(path+"-wal", dst+"-wal")
	db, err := sql.Open("sqlite", "file:"+dst+"?mode=ro")
	if err != nil {
		return nil, err
	}
	defer db.Close()
	rows, err := db.Query(`SELECT name, value FROM moz_cookies
		WHERE host IN ('.google.com', 'google.com', 'messages.google.com', '.messages.google.com')
		ORDER BY lastAccessed`)
	if err != nil {
		return nil, fmt.Errorf("reading %s: %w", path, err)
	}
	defer rows.Close()
	out := map[string]string{}
	for rows.Next() {
		var k, v string
		if err := rows.Scan(&k, &v); err == nil {
			out[k] = v // later (more recently used) rows win
		}
	}
	return out, rows.Err()
}

func copyFile(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.Create(dst)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		out.Close()
		return err
	}
	return out.Close()
}
