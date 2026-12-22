"use strict";

const assert = require("node:assert/strict");

try {
  require("node:sqlite");
} catch {
  console.log("Android node:sqlite driver test skipped: node:sqlite is unavailable on this Node version.");
  process.exit(0);
}

const { createAndroidSqliteDriver } = require("../dist/cjs.cjs");
const sqlite = createAndroidSqliteDriver();

function open(filename) {
  return new Promise((resolve, reject) => {
    const db = new sqlite.Database(
      filename,
      sqlite.OPEN_READWRITE | sqlite.OPEN_CREATE | sqlite.OPEN_FULLMUTEX,
      (error) => error ? reject(error) : resolve(db)
    );
  });
}

function run(db, sql, params) {
  return new Promise((resolve, reject) => {
    db.run(sql, params, function (error) {
      if (error) return reject(error);
      resolve({ lastID: this.lastID, changes: this.changes });
    });
  });
}

function all(db, sql, params) {
  return new Promise((resolve, reject) => {
    db.all(sql, params, (error, rows) => error ? reject(error) : resolve(rows));
  });
}

function get(db, sql, params) {
  return new Promise((resolve, reject) => {
    db.get(sql, params, (error, row) => error ? reject(error) : resolve(row));
  });
}

function close(db) {
  return new Promise((resolve, reject) => {
    db.close((error) => error ? reject(error) : resolve());
  });
}

(async () => {
  const db = await open(":memory:");
  db.serialize(() => {
    db.run("PRAGMA foreign_keys = ON");
  });

  await run(db, "CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, body TEXT NOT NULL, sent INTEGER NOT NULL DEFAULT 0)");
  const inserted = await run(db, "INSERT INTO messages (body) VALUES ($body)", { $body: "hello from node:sqlite" });
  assert.equal(inserted.lastID, 1);
  assert.equal(inserted.changes, 1);

  const row = await get(db, "SELECT id, body, sent FROM messages WHERE id = $id", { $id: 1 });
  assert.deepEqual(row, { id: 1, body: "hello from node:sqlite", sent: 0 });
  assert.equal(Object.getPrototypeOf(row), Object.prototype);

  await run(db, "UPDATE messages SET sent = ? WHERE id = ?", [1, 1]);
  const rows = await all(db, "SELECT body, sent FROM messages WHERE sent = ?", [1]);
  assert.deepEqual(rows, [{ body: "hello from node:sqlite", sent: 1 }]);

  await run(db, "BEGIN IMMEDIATE");
  await run(db, "INSERT INTO messages (body) VALUES (?)", ["rolled back"]);
  await run(db, "ROLLBACK");
  assert.equal((await all(db, "SELECT id FROM messages")).length, 1);

  await close(db);

  const { Sequelize, DataTypes } = require("sequelize");
  const sequelize = new Sequelize({
    dialect: "sqlite",
    storage: ":memory:",
    dialectModule: sqlite,
    logging: false,
    pool: { max: 1, min: 0 }
  });
  try {
    const Message = sequelize.define("Message", {
      body: { type: DataTypes.STRING, allowNull: false }
    }, { timestamps: false });
    await sequelize.sync();
    await Message.create({ body: "sequelize adapter works" });
    assert.equal(await Message.count(), 1);
    const saved = await Message.findOne({ where: { body: "sequelize adapter works" } });
    assert.equal(saved.get("body"), "sequelize adapter works");
    await assert.rejects(
      sequelize.transaction(async (transaction) => {
        await Message.create({ body: "transaction rollback" }, { transaction });
        throw new Error("force rollback");
      }),
      /force rollback/
    );
    assert.equal(await Message.count(), 1);
  } finally {
    await sequelize.close();
  }

  console.log("Android node:sqlite Sequelize-driver and ORM integration smoke passed.");
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
