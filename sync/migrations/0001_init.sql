CREATE TABLE vaults (
  id TEXT PRIMARY KEY,           -- SHA-256 of the device token; the token itself is never stored
  seq INTEGER NOT NULL DEFAULT 0,
  created INTEGER NOT NULL
) WITHOUT ROWID;

CREATE TABLE records (
  vault TEXT NOT NULL REFERENCES vaults(id) ON DELETE CASCADE,
  id TEXT NOT NULL,
  seq INTEGER NOT NULL,
  data TEXT NOT NULL,
  PRIMARY KEY (vault, id)
);
CREATE UNIQUE INDEX records_seq ON records(vault, seq);
