import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  sha256Hex,
  objectKey,
  sanitizeFilename,
  assertTransition,
  isTransitionAllowed,
  classifyError,
} from '../lib/protocol.mjs';
import { createSimStore } from '../lib/store-sim.mjs';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const VECTORS = path.resolve(HERE, '../../../shared/testvectors');
const load = (name) => JSON.parse(fs.readFileSync(path.join(VECTORS, name), 'utf8'));

test('hashing vectors', () => {
  const vectors = load('hashing.json');
  for (const vector of vectors.cases) {
    let bytes;
    if (vector.bytesHex !== undefined) bytes = Buffer.from(vector.bytesHex, 'hex');
    else if (vector.bytesRepeat) bytes = Buffer.alloc(vector.bytesRepeat.count, vector.bytesRepeat.byte);
    else bytes = Buffer.from(vector.utf8 ?? '', 'utf8');
    assert.equal(sha256Hex(bytes), vector.sha256, vector.name);
  }
});

test('object key vectors', () => {
  const vectors = load('keys.json');
  for (const vector of vectors.cases) {
    if (vector.expectedError) {
      assert.throws(
        () => objectKey({
          ownerId: vector.ownerId,
          contentHash: vector.contentHash,
          mimeType: vector.mimeType,
        }),
        new RegExp(vector.expectedError),
        vector.name,
      );
    } else {
      assert.equal(
        objectKey({
          ownerId: vector.ownerId,
          contentHash: vector.contentHash,
          mimeType: vector.mimeType,
        }),
        vector.objectKey,
        vector.name,
      );
    }
  }
});

test('state machine vectors', () => {
  const vectors = load('transitions.json');
  for (const vector of vectors.cases) {
    const label = `${vector.from} -> ${vector.to} by ${vector.actor}`;
    assert.equal(isTransitionAllowed(vector.from, vector.to, vector.actor), vector.allowed, label);
    if (vector.allowed) assertTransition(vector.from, vector.to, vector.actor);
    else assert.throws(() => assertTransition(vector.from, vector.to, vector.actor), /E_STATE/, label);
  }
});

test('error classification vectors', () => {
  const vectors = load('errors.json');
  for (const vector of vectors.cases) {
    const actual = classifyError(vector.input);
    const expected = vector.expected;
    assert.equal(actual.code, expected.code, vector.name);
    assert.equal(actual.retryable, expected.retryable, vector.name);
    assert.equal(actual.action, expected.action, vector.name);
    assert.equal(actual.maybePaused, expected.maybePaused ?? false, vector.name);
    if (expected.retryAfterMs !== undefined) {
      assert.equal(actual.retryAfterMs, expected.retryAfterMs, vector.name);
    }
  }
});

test('filename vectors', () => {
  const vectors = load('filenames.json');
  for (const vector of vectors.cases) {
    const repeated = vector.input.originalFilenameRepeat;
    const originalFilename = repeated
      ? repeated.char.repeat(repeated.count) + (repeated.suffix ?? '')
      : vector.input.originalFilename;

    const expected = vector.expectedRepeat
      ? vector.expectedRepeat.char.repeat(vector.expectedRepeat.count) + (vector.expectedRepeat.suffix ?? '')
      : vector.expected;

    const actual = sanitizeFilename({
      originalFilename,
      contentHash: vectors.contentHashForFallback,
      mimeType: vector.input.mimeType,
    });

    assert.equal(actual, expected, vector.name);
    assert.ok(actual.length <= vectors.maxChars, `${vector.name}: length ${actual.length}`);
    if (vector.expectedLength !== undefined) assert.equal(actual.length, vector.expectedLength, vector.name);
  }
});

test('the local store cannot see another owner\'s rows', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'loopcheck-sim-'));
  try {
    const store = createSimStore({ dir });
    const { userId } = await store.signIn({ email: 'a@example.invalid', password: 'secret-a' });

    const hash = 'ef3dba5c3bdd36aca927ea308698337ea2caa98af1c3dd94c3e6baa53a1a1498';
    store._seedForeignRow({
      content_hash: hash,
      object_key: `11111111-1111-4111-8111-111111111111/ef/${hash}.jpg`,
      state: 'uploaded',
    });

    assert.deepEqual(await store.listByState('uploaded'), [], 'other owner must be invisible');
    assert.equal(await store.findByHash(hash), null, 'other owner must not be findable by hash');

    const own = await store.insertPending({
      content_hash: hash,
      byte_size: 4,
      mime_type: 'image/jpeg',
      object_key: `${userId}/ef/${hash}.jpg`,
      original_filename: 'x.jpg',
      captured_at: null,
      device_id: 'test',
      state: 'pending',
    });
    assert.equal(own.duplicate, false);
    assert.equal(own.row.state, 'pending');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('the local store enforces the transition guard', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'loopcheck-sim-'));
  try {
    const store = createSimStore({ dir });
    const { userId } = await store.signIn({ email: 'b@example.invalid', password: 'secret-b' });
    const hash = 'ad7facb2586fc6e966c004d7d1d16b024f5805ff7cb47c7a85dabd8b48892ca7';
    const { row } = await store.insertPending({
      content_hash: hash,
      byte_size: 6,
      mime_type: 'image/jpeg',
      object_key: `${userId}/ad/${hash}.jpg`,
      original_filename: 'y.jpg',
      captured_at: null,
      device_id: 'test',
      state: 'pending',
    });

    await assert.rejects(
      () => store.markState({ id: row.id, from: 'pending', patch: { state: 'downloaded' } }),
      /E_STATE/,
    );
    assert.equal((await store.getRow(row.id)).state, 'pending');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
