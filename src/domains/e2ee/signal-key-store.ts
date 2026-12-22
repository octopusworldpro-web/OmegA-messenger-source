import { createCipheriv, createDecipheriv, randomBytes, scryptSync } from "node:crypto";
import { mkdir, readFile, rename, rm, stat, writeFile } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";

export interface SignalKeyPairRecord {
  publicKey: string;
  privateKey: string;
}

export interface SignalSignedPreKeyRecord extends SignalKeyPairRecord {
  keyId: number;
  signature: string;
  createdAt: number;
}

export interface SignalDeviceRecord {
  deviceId: string;
  waDeviceId: number;
  registeredAt: number;
  icdcSequence: number;
}

export interface SignalSessionAddress {
  name: string;
  deviceId: number;
}

export interface SignalStoreOptions {
  accountId: string;
  storagePath: string;
  /** Secret used only to encrypt the local store; supply at least 32 bytes. */
  encryptionKey: string | Buffer;
}

interface SignalStoreState {
  version: 1;
  accountId: string;
  identityKeyPair?: SignalKeyPairRecord;
  /** Separate long-lived X25519 static key for the Messenger Noise channel. */
  noiseKeyPair?: SignalKeyPairRecord;
  registrationId?: number;
  signedPreKeys: Record<string, SignalSignedPreKeyRecord>;
  oneTimePreKeys: Record<string, SignalKeyPairRecord>;
  kyberPreKeys: Record<string, string>;
  usedKyberPreKeys: Record<string, string[]>;
  sessions: Record<string, string>;
  trustedIdentities: Record<string, string>;
  senderKeys?: Record<string, string>;
  senderKeyDistributions?: Record<string, string[]>;
  device?: SignalDeviceRecord;
  /** Facebook IQ result acknowledgements, persisted across process restarts. */
  publishedPreKeys?: Record<string, number>;
  /** Monotonic one-time-prekey ID high-water mark; prevents reuse after consumption. */
  nextPreKeyId?: number;
  publishedSignedPreKeyId?: number;
  signedPreKeyPublishedAt?: number;
  /** Encrypted-at-rest native Messenger stanzas awaiting server acknowledgement. */
  pendingMessengerMessages?: Record<string, { stanza: string; createdAt: number }>;
  /** Last observed group member/device set, used to rotate Sender Keys on change. */
  groupMemberships?: Record<string, string[]>;
}

interface EncryptedEnvelope {
  version: 1;
  salt: string;
  iv: string;
  tag: string;
  ciphertext: string;
}

const emptyState = (accountId: string): SignalStoreState => ({
  version: 1,
  accountId,
  signedPreKeys: {},
  oneTimePreKeys: {},
  kyberPreKeys: {},
  usedKyberPreKeys: {},
  sessions: {},
  trustedIdentities: {},
  senderKeys: {},
  senderKeyDistributions: {},
  publishedPreKeys: {}
});

function requireText(value: unknown, label: string): string {
  if (typeof value !== "string" || !value.trim()) {
    throw new TypeError(`${label} must be a non-empty string`);
  }
  return value.trim();
}

function requireBytes(value: unknown, label: string): string {
  const normalized = requireText(value, label);
  if (!/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(normalized)) {
    throw new TypeError(`${label} must be base64-encoded bytes`);
  }
  return normalized;
}

function requireId(value: unknown, label: string): number {
  if (!Number.isSafeInteger(value) || Number(value) < 0) {
    throw new TypeError(`${label} must be a non-negative safe integer`);
  }
  return Number(value);
}

function addressKey(address: SignalSessionAddress): string {
  const name = requireText(address?.name, "address.name");
  const deviceId = requireId(address?.deviceId, "address.deviceId");
  return `${name}.${deviceId}`;
}

function deriveKey(secret: string | Buffer, salt: Buffer): Buffer {
  const material = Buffer.isBuffer(secret) ? secret : Buffer.from(secret, "utf8");
  if (material.length < 32) {
    throw new TypeError("Signal store encryptionKey must contain at least 32 bytes");
  }
  return scryptSync(material, salt, 32);
}

function encryptState(state: SignalStoreState, secret: string | Buffer): EncryptedEnvelope {
  const salt = randomBytes(16);
  const iv = randomBytes(12);
  const cipher = createCipheriv("aes-256-gcm", deriveKey(secret, salt), iv);
  const ciphertext = Buffer.concat([
    cipher.update(JSON.stringify(state), "utf8"),
    cipher.final()
  ]);
  return {
    version: 1,
    salt: salt.toString("base64"),
    iv: iv.toString("base64"),
    tag: cipher.getAuthTag().toString("base64"),
    ciphertext: ciphertext.toString("base64")
  };
}

function decryptState(envelope: EncryptedEnvelope, secret: string | Buffer): SignalStoreState {
  if (envelope?.version !== 1) {
    throw new Error("Unsupported Signal store envelope version");
  }
  const salt = Buffer.from(requireBytes(envelope.salt, "envelope.salt"), "base64");
  const iv = Buffer.from(requireBytes(envelope.iv, "envelope.iv"), "base64");
  const tag = Buffer.from(requireBytes(envelope.tag, "envelope.tag"), "base64");
  const ciphertext = Buffer.from(requireBytes(envelope.ciphertext, "envelope.ciphertext"), "base64");
  if (salt.length !== 16 || iv.length !== 12 || tag.length !== 16) {
    throw new Error("Invalid Signal store envelope parameters");
  }
  const decipher = createDecipheriv("aes-256-gcm", deriveKey(secret, salt), iv);
  decipher.setAuthTag(tag);
  const parsed = JSON.parse(Buffer.concat([
    decipher.update(ciphertext),
    decipher.final()
  ]).toString("utf8")) as SignalStoreState;
  if (parsed.version !== 1 || typeof parsed.accountId !== "string") {
    throw new Error("Invalid Signal store payload");
  }
  return parsed;
}

export interface SignalKeyStore {
  readonly accountId: string;
  setDeviceRecord(record: SignalDeviceRecord): Promise<void>;
  getDeviceRecord(): SignalDeviceRecord | undefined;
  setIdentityKeyPair(record: SignalKeyPairRecord): Promise<void>;
  getIdentityKeyPair(): SignalKeyPairRecord | undefined;
  setNoiseKeyPair(record: SignalKeyPairRecord): Promise<void>;
  getNoiseKeyPair(): SignalKeyPairRecord | undefined;
  setRegistrationId(id: number): Promise<void>;
  getRegistrationId(): number | undefined;
  storeSignedPreKey(record: SignalSignedPreKeyRecord): Promise<void>;
  loadSignedPreKey(keyId: number): SignalSignedPreKeyRecord | undefined;
  listSignedPreKeyIds(): number[];
  removeSignedPreKey(keyId: number): Promise<void>;
  storePreKey(keyId: number, record: SignalKeyPairRecord): Promise<void>;
  loadPreKey(keyId: number): SignalKeyPairRecord | undefined;
  listPreKeyIds(): number[];
  /** Atomically reserves a never-before-used contiguous prekey ID range. */
  reservePreKeyIds(count: number): Promise<number>;
  listUnpublishedPreKeyIds(): number[];
  markPreKeysPublished(keyIds: number[], publishedAt?: number): Promise<void>;
  isSignedPreKeyPublished(keyId: number): boolean;
  markSignedPreKeyPublished(keyId: number, publishedAt?: number): Promise<void>;
  removePreKey(keyId: number): Promise<void>;
  storeKyberPreKey(keyId: number, serializedRecord: string): Promise<void>;
  loadKyberPreKey(keyId: number): string | undefined;
  listKyberPreKeyIds(): number[];
  markKyberPreKeyUsed(keyId: number, signedPreKeyId: number, baseKey: string): Promise<void>;
  /** Atomically claims a one-time Kyber prekey and returns its encrypted-at-rest serialized record. */
  consumeKyberPreKey(keyId: number, signedPreKeyId: number, baseKey: string): Promise<string>;
  hasKyberPreKeyBeenUsed(keyId: number): boolean;
  storeSenderKey(address: SignalSessionAddress, groupId: string, serializedRecord: string): Promise<void>;
  loadSenderKey(address: SignalSessionAddress, groupId: string): string | undefined;
  removeSenderKey(address: SignalSessionAddress, groupId: string): Promise<void>;
  getSenderKeyDistributionRecipients(address: SignalSessionAddress, groupId: string): string[];
  markSenderKeyDistributionDelivered(address: SignalSessionAddress, groupId: string, recipient: SignalSessionAddress): Promise<void>;
  clearSenderKeyDistribution(address: SignalSessionAddress, groupId: string): Promise<void>;
  storeSession(address: SignalSessionAddress, serializedRecord: string): Promise<void>;
  loadSession(address: SignalSessionAddress): string | undefined;
  removeSession(address: SignalSessionAddress): Promise<void>;
  isTrustedIdentity(address: SignalSessionAddress, identityKey: string): boolean;
  getIdentity(address: SignalSessionAddress): string | undefined;
  saveIdentity(address: SignalSessionAddress, identityKey: string): Promise<boolean>;
  deleteIdentity(address: SignalSessionAddress): Promise<void>;
  flush(): Promise<void>;
  getGroupMembershipSnapshot(groupId: string): string[] | undefined;
  listGroupMembershipSnapshots(): Array<{ groupId: string; members: string[] }>;
  setGroupMembershipSnapshot(groupId: string, members: string[]): Promise<void>;
  enqueuePendingMessengerMessage(id: string, stanza: string): Promise<void>;
  listPendingMessengerMessages(): Array<{ id: string; stanza: string; createdAt: number }>;
  removePendingMessengerMessage(id: string): Promise<void>;
  close(): Promise<void>;
}

export async function createSignalKeyStore(options: SignalStoreOptions): Promise<SignalKeyStore> {
  const accountId = requireText(options?.accountId, "accountId");
  const requestedStoragePath = resolve(requireText(options?.storagePath, "storagePath"));
  // Existing directories are store roots; file paths retain their exact location.
  let storagePath = requestedStoragePath;
  try {
    const pathInfo = await stat(requestedStoragePath);
    if (pathInfo.isDirectory()) storagePath = join(requestedStoragePath, "signal.store");
    else if (!pathInfo.isFile()) throw new TypeError("storagePath must point to a regular file or directory");
  } catch (error) {
    if ((error as NodeJS.ErrnoException)?.code !== "ENOENT") throw error;
  }
  const secret = options?.encryptionKey;
  if (!Buffer.isBuffer(secret) && typeof secret !== "string") {
    throw new TypeError("encryptionKey must be a string or Buffer");
  }
  deriveKey(secret, Buffer.alloc(16));

  let state = emptyState(accountId);
  let closed = false;
  let queue: Promise<void> = Promise.resolve();

  try {
    const raw = await readFile(storagePath, "utf8");
    const parsed = JSON.parse(raw) as EncryptedEnvelope;
    let loaded: SignalStoreState;
    try {
      loaded = decryptState(parsed, secret);
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      if (/authenticate|bad decrypt|unable to authenticate/i.test(message)) {
        throw new Error("Signal store authentication failed: the supplied encryptionKey does not match this persisted store or the encrypted file is corrupted", { cause: error });
      }
      throw error;
    }
    if (loaded.accountId !== accountId) {
      throw new Error("Signal store belongs to a different account");
    }
    state = loaded;
  } catch (error) {
    if ((error as NodeJS.ErrnoException)?.code !== "ENOENT") {
      throw error;
    }
  }

  const persist = async () => {
    const temporary = `${storagePath}.${process.pid}.${randomBytes(6).toString("hex")}.tmp`;
    await mkdir(dirname(storagePath), { recursive: true, mode: 0o700 });
    const payload = JSON.stringify(encryptState(state, secret));
    try {
      await writeFile(temporary, payload, { encoding: "utf8", mode: 0o600, flag: "wx" });
      await rename(temporary, storagePath);
    } catch (error) {
      await rm(temporary, { force: true }).catch(() => undefined);
      throw error;
    }
  };

  const mutate = (change: (draft: SignalStoreState) => void): Promise<void> => {
    if (closed) return Promise.reject(new Error("Signal key store is closed"));
    const operation = queue.then(async () => {
      const previous = state;
      const draft = structuredClone(state);
      change(draft);
      state = draft;
      try {
        await persist();
      } catch (error) {
        state = previous;
        throw error;
      }
    });
    queue = operation.catch(() => undefined);
    return operation;
  };

  const snapshot = () => structuredClone(state);
  const store: SignalKeyStore = {
    accountId,
    setDeviceRecord: (record) => mutate((draft) => {
      const deviceId = requireText(record?.deviceId, "device.deviceId");
      const waDeviceId = requireId(record?.waDeviceId, "device.waDeviceId");
      const registeredAt = requireId(record?.registeredAt, "device.registeredAt");
      const icdcSequence = requireId(record?.icdcSequence, "device.icdcSequence");
      if (waDeviceId < 1) throw new TypeError("device.waDeviceId must be positive");
      draft.device = { deviceId, waDeviceId, registeredAt, icdcSequence };
    }),
    getDeviceRecord: () => snapshot().device,
    setIdentityKeyPair: (record) => mutate((draft) => {
      draft.identityKeyPair = {
        publicKey: requireBytes(record?.publicKey, "identity.publicKey"),
        privateKey: requireBytes(record?.privateKey, "identity.privateKey")
      };
    }),
    getIdentityKeyPair: () => snapshot().identityKeyPair,
    setNoiseKeyPair: (record) => mutate((draft) => {
      const publicKey = requireBytes(record?.publicKey, "noise.publicKey");
      const privateKey = requireBytes(record?.privateKey, "noise.privateKey");
      if (Buffer.from(publicKey, "base64").length !== 32 || Buffer.from(privateKey, "base64").length !== 32) {
        throw new TypeError("Messenger Noise key pair must contain 32-byte X25519 keys");
      }
      draft.noiseKeyPair = { publicKey, privateKey };
    }),
    getNoiseKeyPair: () => snapshot().noiseKeyPair,
    setRegistrationId: (id) => mutate((draft) => { draft.registrationId = requireId(id, "registrationId"); }),
    getRegistrationId: () => snapshot().registrationId,
    storeSignedPreKey: (record) => mutate((draft) => {
      const keyId = requireId(record?.keyId, "signedPreKey.keyId");
      draft.signedPreKeys[String(keyId)] = {
        keyId,
        publicKey: requireBytes(record.publicKey, "signedPreKey.publicKey"),
        privateKey: requireBytes(record.privateKey, "signedPreKey.privateKey"),
        signature: requireBytes(record.signature, "signedPreKey.signature"),
        createdAt: requireId(record.createdAt, "signedPreKey.createdAt")
      };
    }),
    loadSignedPreKey: (keyId) => snapshot().signedPreKeys[String(requireId(keyId, "keyId"))],
    listSignedPreKeyIds: () => Object.keys(snapshot().signedPreKeys).map(Number).sort((a, b) => a - b),
    removeSignedPreKey: (keyId) => mutate((draft) => { delete draft.signedPreKeys[String(requireId(keyId, "keyId"))]; }),
    storePreKey: (keyId, record) => mutate((draft) => {
      const id = requireId(keyId, "keyId");
      draft.oneTimePreKeys[String(id)] = {
        publicKey: requireBytes(record?.publicKey, "preKey.publicKey"),
        privateKey: requireBytes(record?.privateKey, "preKey.privateKey")
      };
    }),
    loadPreKey: (keyId) => snapshot().oneTimePreKeys[String(requireId(keyId, "keyId"))],
    listPreKeyIds: () => Object.keys(snapshot().oneTimePreKeys).map(Number).sort((a, b) => a - b),
    reservePreKeyIds: async (count) => {
      if (!Number.isSafeInteger(count) || count < 1 || count > 1000) {
        throw new RangeError("Prekey ID reservation count must be between 1 and 1000");
      }
      if (closed) throw new Error("Signal key store is closed");
      let firstId = 0;
      const operation = queue.then(async () => {
        const previous = state;
        const draft = structuredClone(state);
        const existingIds = Object.keys(draft.oneTimePreKeys).map(Number);
        const acknowledgedIds = Object.keys(draft.publishedPreKeys || {}).map(Number);
        const maxUsedId = Math.max(0, ...existingIds, ...acknowledgedIds);
        firstId = Math.max(draft.nextPreKeyId || 1, maxUsedId + 1);
        const lastId = firstId + count - 1;
        if (!Number.isSafeInteger(lastId) || lastId > 0xffffff) {
          throw new RangeError("Messenger one-time prekey ID space is exhausted");
        }
        draft.nextPreKeyId = lastId + 1;
        state = draft;
        try {
          await persist();
        } catch (error) {
          state = previous;
          throw error;
        }
      });
      queue = operation.catch(() => undefined);
      await operation;
      return firstId;
    },
    listUnpublishedPreKeyIds: () => {
      const current = snapshot();
      const published = current.publishedPreKeys || {};
      return Object.keys(current.oneTimePreKeys).map(Number).filter((keyId) => published[String(keyId)] === undefined).sort((a, b) => a - b);
    },
    markPreKeysPublished: (keyIds, publishedAt = Date.now()) => mutate((draft) => {
      if (!Array.isArray(keyIds) || !Number.isSafeInteger(publishedAt) || publishedAt < 0) {
        throw new TypeError("PreKey publication acknowledgement is invalid");
      }
      draft.publishedPreKeys ||= {};
      for (const rawId of keyIds) {
        const keyId = requireId(rawId, "preKeyId");
        if (!draft.oneTimePreKeys[String(keyId)]) throw new Error(`Cannot acknowledge unknown one-time prekey ${keyId}`);
        draft.publishedPreKeys[String(keyId)] = publishedAt;
      }
    }),
    isSignedPreKeyPublished: (keyId) => snapshot().publishedSignedPreKeyId === requireId(keyId, "signedPreKeyId"),
    markSignedPreKeyPublished: (keyId, publishedAt = Date.now()) => mutate((draft) => {
      const normalizedId = requireId(keyId, "signedPreKeyId");
      if (!draft.signedPreKeys[String(normalizedId)]) throw new Error(`Cannot acknowledge unknown signed prekey ${normalizedId}`);
      if (!Number.isSafeInteger(publishedAt) || publishedAt < 0) throw new TypeError("Signed PreKey publication timestamp is invalid");
      draft.publishedSignedPreKeyId = normalizedId;
      draft.signedPreKeyPublishedAt = publishedAt;
    }),
    removePreKey: (keyId) => mutate((draft) => { delete draft.oneTimePreKeys[String(requireId(keyId, "keyId"))]; }),
    storeKyberPreKey: (keyId, serializedRecord) => mutate((draft) => {
      draft.kyberPreKeys[String(requireId(keyId, "kyberPreKeyId"))] = requireBytes(serializedRecord, "Kyber pre-key record");
    }),
    loadKyberPreKey: (keyId) => snapshot().kyberPreKeys[String(requireId(keyId, "kyberPreKeyId"))],
    listKyberPreKeyIds: () => Object.keys(snapshot().kyberPreKeys).map(Number).sort((a, b) => a - b),
    markKyberPreKeyUsed: (keyId, signedPreKeyId, baseKey) => mutate((draft) => {
      const id = String(requireId(keyId, "kyberPreKeyId"));
      const signedId = requireId(signedPreKeyId, "signedPreKeyId");
      const normalizedBaseKey = requireBytes(baseKey, "baseKey");
      if (!draft.kyberPreKeys[id]) throw new Error(`Kyber pre-key ${id} not found`);
      const existing = draft.usedKyberPreKeys[id] || [];
      if (existing.length > 0) {
        const marker = `${signedId}:${normalizedBaseKey}`;
        if (existing.includes(marker)) throw new Error("Kyber pre-key base key reuse detected");
        throw new Error("Kyber pre-key has already been consumed");
      }
      draft.usedKyberPreKeys[id] = [`${signedId}:${normalizedBaseKey}`];
    }),
    consumeKyberPreKey: async (keyId, signedPreKeyId, baseKey) => {
      if (closed) throw new Error("Signal key store is closed");
      const id = String(requireId(keyId, "kyberPreKeyId"));
      const signedId = requireId(signedPreKeyId, "signedPreKeyId");
      const normalizedBaseKey = requireBytes(baseKey, "baseKey");
      let serialized: string | undefined;
      const operation = queue.then(async () => {
        const previous = state;
        const draft = structuredClone(state);
        serialized = draft.kyberPreKeys[id];
        if (!serialized) throw new Error(`Kyber pre-key ${id} not found`);
        const existing = draft.usedKyberPreKeys[id] || [];
        if (existing.length) {
          const marker = `${signedId}:${normalizedBaseKey}`;
          if (existing.includes(marker)) throw new Error("Kyber pre-key base key reuse detected");
          throw new Error("Kyber pre-key has already been consumed");
        }
        draft.usedKyberPreKeys[id] = [`${signedId}:${normalizedBaseKey}`];
        state = draft;
        try {
          await persist();
        } catch (error) {
          state = previous;
          throw error;
        }
      });
      queue = operation.catch(() => undefined);
      await operation;
      return serialized!;
    },
    hasKyberPreKeyBeenUsed: (keyId) => Boolean(snapshot().usedKyberPreKeys[String(requireId(keyId, "kyberPreKeyId"))]?.length),
    storeSenderKey: (address, groupId, serializedRecord) => mutate((draft) => {
      const group = requireText(groupId, "groupId");
      draft.senderKeys ||= {};
      draft.senderKeys[`${addressKey(address)}|${group}`] = requireBytes(serializedRecord, "sender key record");
    }),
    loadSenderKey: (address, groupId) => snapshot().senderKeys?.[`${addressKey(address)}|${requireText(groupId, "groupId")}`],
    removeSenderKey: (address, groupId) => mutate((draft) => {
      delete draft.senderKeys?.[`${addressKey(address)}|${requireText(groupId, "groupId")}`];
    }),
    getSenderKeyDistributionRecipients: (address, groupId) =>
      [...(snapshot().senderKeyDistributions?.[`${addressKey(address)}|${requireText(groupId, "groupId")}`] || [])],
    markSenderKeyDistributionDelivered: (address, groupId, recipient) => mutate((draft) => {
      const key = `${addressKey(address)}|${requireText(groupId, "groupId")}`;
      const recipientKey = addressKey(recipient);
      draft.senderKeyDistributions ||= {};
      const recipients = new Set(draft.senderKeyDistributions[key] || []);
      recipients.add(recipientKey);
      draft.senderKeyDistributions[key] = [...recipients].sort();
    }),
    clearSenderKeyDistribution: (address, groupId) => mutate((draft) => {
      delete draft.senderKeyDistributions?.[`${addressKey(address)}|${requireText(groupId, "groupId")}`];
    }),
    getGroupMembershipSnapshot: (groupId) => snapshot().groupMemberships?.[requireText(groupId, "groupId")],
    listGroupMembershipSnapshots: () => Object.entries(snapshot().groupMemberships || {}).map(([groupId, members]) => ({ groupId, members: [...members] })),
    setGroupMembershipSnapshot: (groupId, members) => mutate((draft) => {
      const key = requireText(groupId, "groupId");
      if (!Array.isArray(members) || members.some((member) => typeof member !== "string" || !member.trim())) throw new TypeError("group membership snapshot must be an array of non-empty strings");
      draft.groupMemberships ||= {};
      draft.groupMemberships[key] = [...new Set(members.map((member) => member.trim()))].sort();
    }),
    enqueuePendingMessengerMessage: (id, stanza) => mutate((draft) => {
      const key = requireText(id, "message id");
      const encoded = requireBytes(stanza, "pending Messenger stanza");
      draft.pendingMessengerMessages ||= {};
      const existing = draft.pendingMessengerMessages[key];
      if (existing && existing.stanza !== encoded) throw new Error(`Pending Messenger message ID collision: ${key}`);
      draft.pendingMessengerMessages[key] = existing || { stanza: encoded, createdAt: Date.now() };
    }),
    listPendingMessengerMessages: () => Object.entries(snapshot().pendingMessengerMessages || {}).map(([id, item]) => ({ id, stanza: item.stanza, createdAt: item.createdAt })).sort((a, b) => a.createdAt - b.createdAt),
    removePendingMessengerMessage: (id) => mutate((draft) => { delete draft.pendingMessengerMessages?.[requireText(id, "message id")]; }),
    storeSession: (address, serializedRecord) => mutate((draft) => {
      draft.sessions[addressKey(address)] = requireBytes(serializedRecord, "session record");
    }),
    loadSession: (address) => snapshot().sessions[addressKey(address)],
    removeSession: (address) => mutate((draft) => { delete draft.sessions[addressKey(address)]; }),
    isTrustedIdentity: (address, identityKey) => {
      const existing = snapshot().trustedIdentities[addressKey(address)];
      return existing === undefined || existing === requireBytes(identityKey, "identityKey");
    },
    getIdentity: (address) => snapshot().trustedIdentities[addressKey(address)],
    saveIdentity: async (address, identityKey) => {
      const key = addressKey(address);
      const normalized = requireBytes(identityKey, "identityKey");
      const changed = snapshot().trustedIdentities[key] !== normalized;
      await mutate((draft) => { draft.trustedIdentities[key] = normalized; });
      return changed;
    },
    deleteIdentity: (address) => mutate((draft) => { delete draft.trustedIdentities[addressKey(address)]; }),
    flush: async () => { await queue; },
    close: async () => { await queue; closed = true; }
  };

  return store;
}
