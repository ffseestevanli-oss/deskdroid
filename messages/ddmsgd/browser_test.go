package main

import (
	"database/sql"
	"os"
	"path/filepath"
	"testing"
)

func TestGoogleCookiesFromFirefox(t *testing.T) {
	home := t.TempDir()
	if _, err := googleCookiesFromFirefox(home); err == nil {
		t.Fatal("want an error with no profile")
	}
	dir := filepath.Join(home, ".mozilla/firefox/abc.default-release")
	os.MkdirAll(dir, 0o700)
	db, err := sql.Open("sqlite", filepath.Join(dir, "cookies.sqlite"))
	if err != nil {
		t.Fatal(err)
	}
	// The columns DeskDroid reads, as Firefox names them.
	_, err = db.Exec(`CREATE TABLE moz_cookies (id INTEGER PRIMARY KEY, name TEXT, value TEXT, host TEXT, lastAccessed INTEGER);
		INSERT INTO moz_cookies (name, value, host, lastAccessed) VALUES
		 ('SAPISID', 'old', '.google.com', 1), ('SAPISID', 'new', '.google.com', 2),
		 ('SID', 'sid', '.google.com', 1), ('OSID', 'osid', 'messages.google.com', 1),
		 ('tracker', 'x', '.example.com', 1);`)
	db.Close()
	if err != nil {
		t.Fatal(err)
	}
	c, err := googleCookiesFromFirefox(home)
	if err != nil {
		t.Fatal(err)
	}
	if c["SAPISID"] != "new" || c["SID"] != "sid" || c["OSID"] != "osid" || c["tracker"] != "" {
		t.Fatalf("cookies %v", c)
	}
}
