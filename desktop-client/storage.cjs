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
    INSERT OR IGNORE INTO schema_migrations VALUES (1, CURRENT_TIMESTAMP);
    COMMIT;`);
  const read = db.prepare('SELECT value FROM client_settings WHERE key = ?');
  const write = db.prepare('INSERT INTO client_settings VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value');
  return {
    profiles: () => db.prepare('SELECT origin, username, provider FROM server_profiles ORDER BY last_login DESC LIMIT 12').all(),
    remember: (origin, username, provider) => db.prepare(`
      INSERT INTO server_profiles VALUES (?, ?, ?, CURRENT_TIMESTAMP)
      ON CONFLICT(origin) DO UPDATE SET username=excluded.username, provider=excluded.provider, last_login=excluded.last_login
    `).run(origin, username, provider),
    clearProfiles: () => db.exec('DELETE FROM server_profiles'),
    bounds: () => JSON.parse(read.get('windowBounds')?.value ?? 'null'),
    saveBounds: bounds => write.run('windowBounds', JSON.stringify(bounds)),
    close: () => db.close()
  };
}

module.exports = { openStorage };
