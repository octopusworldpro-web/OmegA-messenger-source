import { EventEmitter } from "node:events";
import { createRequire } from "node:module";
import path from "node:path";

type Callback = ((error?: Error | null, result?: unknown) => void) | undefined;

const OPEN_READONLY = 0x00000001;
const OPEN_READWRITE = 0x00000002;
const OPEN_CREATE = 0x00000004;
const OPEN_FULLMUTEX = 0x00010000;

function splitParameters(parameters: unknown, callback: Callback): [unknown, Callback] {
  if (typeof parameters === "function") return [undefined, parameters as Callback];
  return [parameters, callback];
}

function invoke(statement: any, method: "run" | "all" | "get", parameters: unknown): any {
  if (Array.isArray(parameters)) return statement[method](...parameters);
  if (parameters && typeof parameters === "object") return statement[method](parameters);
  return statement[method]();
}

/**
 * Adapts Node 22+ node:sqlite's synchronous API to the callback-shaped
 * sqlite3 driver contract expected by Sequelize v6. It is only constructed
 * by the Android Node 24 runtime; desktop FCA continues to use sqlite3.
 */
export function createAndroidSqliteDriver(): Record<string, any> {
  const requireFromRuntime = createRequire(path.resolve(process.env.OMEGA_RUNTIME_ROOT || process.cwd(), "package.json"));
  const { DatabaseSync } = requireFromRuntime("node:sqlite");

  class AndroidDatabase extends EventEmitter {
    readonly filename: string;
    uuid?: string;
    private readonly database!: any;

    constructor(filename: string, mode = OPEN_READWRITE | OPEN_CREATE, callback?: Callback) {
      super();
      this.filename = filename;
      try {
        this.database = new DatabaseSync(filename, {
          readOnly: (mode & OPEN_READONLY) !== 0,
          timeout: 5000,
          enableForeignKeyConstraints: false
        });
      } catch (error) {
        if (callback) {
          const done = callback;
          process.nextTick(() => done(error instanceof Error ? error : new Error(String(error))));
          return;
        }
        throw error;
      }
      if (callback) {
        const done = callback;
        process.nextTick(() => done(null));
      }
    }

    run(sql: string, parameters?: unknown, callback?: Callback): this {
      const [bindings, done] = splitParameters(parameters, callback);
      try {
        const result = invoke(this.database.prepare(sql), "run", bindings);
        if (done) {
          done.call({
            lastID: Number(result.lastInsertRowid),
            changes: Number(result.changes)
          }, null);
        }
      } catch (error) {
        if (done) done(error instanceof Error ? error : new Error(String(error)));
        else throw error;
      }
      return this;
    }

    all(sql: string, parameters?: unknown, callback?: Callback): this {
      const [bindings, done] = splitParameters(parameters, callback);
      try {
        const rows = invoke(this.database.prepare(sql), "all", bindings)
          .map((row: Record<string, unknown>) => ({ ...row }));
        if (done) done(null, rows);
      } catch (error) {
        if (done) done(error instanceof Error ? error : new Error(String(error)));
        else throw error;
      }
      return this;
    }

    get(sql: string, parameters?: unknown, callback?: Callback): this {
      const [bindings, done] = splitParameters(parameters, callback);
      try {
        const row = invoke(this.database.prepare(sql), "get", bindings);
        if (done) done(null, row === undefined ? undefined : { ...row });
      } catch (error) {
        if (done) done(error instanceof Error ? error : new Error(String(error)));
        else throw error;
      }
      return this;
    }

    exec(sql: string, callback?: Callback): this {
      try {
        this.database.exec(sql);
        if (callback) callback(null);
      } catch (error) {
        if (callback) callback(error instanceof Error ? error : new Error(String(error)));
        else throw error;
      }
      return this;
    }

    close(callback?: Callback): this {
      try {
        this.database.close();
        if (callback) callback(null);
      } catch (error) {
        if (callback) callback(error instanceof Error ? error : new Error(String(error)));
        else throw error;
      }
      return this;
    }

    serialize(callback?: () => void): this {
      callback?.();
      return this;
    }

    parallelize(callback?: () => void): this {
      callback?.();
      return this;
    }

    configure(_option: string, _value: unknown): this {
      return this;
    }
  }

  const driver: Record<string, any> = {};
  Object.assign(driver, {
    Database: AndroidDatabase,
    OPEN_READONLY,
    OPEN_READWRITE,
    OPEN_CREATE,
    OPEN_FULLMUTEX,
    verbose: () => driver
  });
  return driver;
}
