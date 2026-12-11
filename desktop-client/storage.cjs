const { DatabaseSync } = require('node:sqlite');

function openStorage(file) {
  const db = new DatabaseSync(file);
  db.exec(`PRAGMA foreign_keys = ON;
    CREATE TABLE IF NOT EXISTS schema_migrations (version INTEGER PRIMARY KEY, installed_at TEXT NOT NULL);
    BEGIN IMMEDIATE;
    CREATE TABLE IF NOT EXISTS server_profiles (
      origin TEXT PRIMARY KEY, username TEXT NOT NULL, provider TEXT NOT NULL, last_login TEXT NOT NULL
    );
    CREATE TABLE IF NOT EXISTS client_settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS server_trust (origin TEXT PRIMARY KEY, ca_pem TEXT NOT NULL);
    INSERT OR IGNORE INTO schema_migrations VALUES (1, CURRENT_TIMESTAMP);
    INSERT OR IGNORE INTO schema_migrations VALUES (2, CURRENT_TIMESTAMP);
    COMMIT;`);
  const read = db.prepare('SELECT value FROM client_settings WHERE key = ?');
  const write = db.prepare('INSERT INTO client_settings VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value');
  return {
    profiles: () => db.prepare('SELECT origin, username, provider FROM server_profiles ORDER BY last_login DESC LIMIT 12').all(),
    remember: (origin, username, provider) => db.prepare(`
      INSERT INTO server_profiles VALUES (?, ?, ?, CURRENT_TIMESTAMP)
      ON CONFLICT(origin) DO UPDATE SET username=excluded.username, provider=excluded.provider, last_login=excluded.last_login
    `).run(origin, username, provider),
    clearProfiles: () => db.exec('BEGIN; DELETE FROM server_profiles; DELETE FROM server_trust; COMMIT;'),
    getCa: origin => db.prepare('SELECT ca_pem FROM server_trust WHERE origin = ?').get(origin)?.ca_pem,
    setCa: (origin, ca) => db.prepare('INSERT INTO server_trust VALUES (?, ?) ON CONFLICT(origin) DO UPDATE SET ca_pem=excluded.ca_pem').run(origin, ca),
    bounds: () => JSON.parse(read.get('windowBounds')?.value ?? 'null'),
    saveBounds: bounds => write.run('windowBounds', JSON.stringify(bounds)),
    close: () => db.close()
  };
}

module.exports = { openStorage };
