#!/usr/bin/env node
// loopcheck — the Phase 1 proof.
//
// Runs the whole protocol against a real Supabase project (--target live) or a
// durable local stand-in (--target sim), then asserts zero residue. The point is
// not the happy path: --kill-each terminates the process at every crash window in
// docs/PROTOCOL.md §3 and requires the next run to finish with zero residue.
// There is no special resume code path — idempotency is the recovery mechanism.

import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

import { objectKey, sanitizeFilename, sha256Hex, MAX_UPLOAD_BYTES } from './lib/protocol.mjs';
import { Journal, readJson, writeJsonAtomic, writeFileAtomic, sha256File } from './lib/journal.mjs';
import { createSimStore } from './lib/store-sim.mjs';
import { createSupabaseStore } from './lib/store-supabase.mjs';
import { preflightEnv, preflightBackend } from './lib/preflight.mjs';
import { StoreError } from './lib/errors.mjs';

const SELF = fileURLToPath(import.meta.url);

// Every point where docs/PROTOCOL.md promises that killing the process is safe.
const KILL_POINTS = [
  'after-insert',
  'after-upload-bytes',
  'after-mark-uploaded',
  'after-download',
  'after-verify',
  'after-write-file',
  'after-mark-downloaded',
  'after-delete-object',
];

// Photo metadata chosen to exercise the hostile-filename rules, not just the
// pretty case: traversal, a Windows device name, illegal characters, no name at
// all, unicode, and a mislabelled extension.
const FIXTURES = [
  { originalFilename: 'IMG_20261204_101500.jpg', mimeType: 'image/jpeg' },
  { originalFilename: '../../etc/escape.jpg', mimeType: 'image/jpeg' },
  { originalFilename: 'CON.jpg', mimeType: 'image/jpeg' },
  { originalFilename: 'a<b>c:d"e|f?g*h.jpg', mimeType: 'image/jpeg' },
  { originalFilename: '', mimeType: 'image/jpeg' },
  { originalFilename: '\u622a\u56fe 2026-12-04 10.15.00.png', mimeType: 'image/png' },
  { originalFilename: 'IMG_0007.HEIC', mimeType: 'image/heic' },
  // Protocol v2: a video rides the same loop; the bytes are opaque to it.
  { originalFilename: 'VID_20261204_101500.mp4', mimeType: 'video/mp4' },
];

// ------------------------------------------------------------------ arguments

function parseArgs(argv) {
  const out = { _: [] };
  for (let i = 0; i < argv.length; i += 1) {
    const token = argv[i];
    if (!token.startsWith('--')) {
      out._.push(token);
      continue;
    }
    const [flag, inline] = token.slice(2).split('=');
    const name = flag.replace(/-([a-z])/g, (_, c) => c.toUpperCase());
    if (inline !== undefined) out[name] = inline;
    else if (argv[i + 1] && !argv[i + 1].startsWith('--')) out[name] = argv[++i];
    else out[name] = true;
  }
  return out;
}

const toInt = (value, fallback) => {
  const n = Number(value);
  return Number.isFinite(n) && n > 0 ? Math.floor(n) : fallback;
};

function usage() {
  return [
    'loopcheck — photo sync protocol harness (docs/PROTOCOL.md)',
    '',
    'Usage: node tools/loopcheck/index.mjs [options]',
    '',
    '  --target sim|live|local   sim (default) = durable local store, no credentials',
    '  --workdir <dir>           workspace (default: <tmp>/loopcheck)',
    '  --count <n>               photos per cycle (default 7)',
    '  --cycles <n>              cycles, each must end with zero residue (default 2)',
    '  --fresh                   wipe the workspace first',
    '  --kill-at <step>          terminate at a step, as if the power failed',
    '  --kill-each               kill at every step, resume, require zero residue',
    '  --help',
    '',
    `  crash windows: ${KILL_POINTS.join(', ')}`,
    '',
    'Live credentials (never committed, never printed):',
    '  SUPABASE_URL, SUPABASE_PUBLISHABLE_KEY (or SUPABASE_ANON_KEY)',
    '  SUPABASE_EMAIL, SUPABASE_PASSWORD',
    '  --target local additionally uses SUPABASE_LOCAL_ANON_KEY if set.',
  ].join('\n');
}

// --------------------------------------------------------------------- payloads

function makePayload(seed, size) {
  if (size > MAX_UPLOAD_BYTES) throw new Error(`E_TOO_LARGE: ${size}`);
  const out = Buffer.alloc(size);
  const magic = Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46, 0x49, 0x46, 0x00, 0x01]);
  magic.copy(out, 0, 0, Math.min(magic.length, size));
  let offset = magic.length;
  let block = Buffer.from(seed, 'utf8');
  while (offset < size) {
    block = crypto.createHash('sha256').update(block).digest();
    offset += block.copy(out, offset, 0, Math.min(block.length, size - offset));
  }
  return out;
}

function createPlan({ runDir, count, seed, ownerId }) {
  const inbox = path.join(runDir, 'inbox');
  fs.mkdirSync(inbox, { recursive: true });
  const photos = [];
  for (let i = 0; i < count; i += 1) {
    const fixture = FIXTURES[i % FIXTURES.length];
    const byteSize = 96 * 1024 + ((i * 7919) % 65536);
    const bytes = makePayload(`${seed}:${i}`, byteSize);
    const contentHash = sha256Hex(bytes);
    const srcPath = path.join(inbox, `${String(i).padStart(2, '0')}.bin`);
    writeFileAtomic(srcPath, bytes);
    photos.push({
      index: i,
      originalFilename: fixture.originalFilename,
      mimeType: fixture.mimeType,
      byteSize,
      contentHash,
      objectKey: objectKey({ ownerId, contentHash, mimeType: fixture.mimeType }),
      capturedAt: new Date(Date.UTC(2026, 11, 1 + (i % 20), 10, 15, 0)).toISOString(),
      srcPath,
    });
  }
  return { protocolVersion: 1, seed, ownerId, deviceId: 'loopcheck-phone', photos };
}

function writeOutboxFile(outbox, name, bytes, expectedHash) {
  fs.mkdirSync(outbox, { recursive: true });
  const ext = path.extname(name);
  const stem = name.slice(0, name.length - ext.length);
  for (let attempt = 1; attempt <= 50; attempt += 1) {
    const candidate = path.join(outbox, attempt === 1 ? name : `${stem} (${attempt})${ext}`);
    if (!fs.existsSync(candidate)) {
      writeFileAtomic(candidate, bytes);
      return candidate;
    }
    if (sha256File(candidate) === expectedHash) return candidate;
  }
  throw new Error(`E_LOCAL_NAME_COLLISION: ${name}`);
}

// -------------------------------------------------------------------- the loop

function makeKill(label) {
  if (!label) return () => {};
  let fired = false;
  return (at) => {
    if (fired || at !== label) return;
    fired = true;
    process.stderr.write(`\nKILLED at ${at} — simulated power loss, exit 137\n`);
    process.exit(137);
  };
}

async function produce({ store, plan, ctx }) {
  for (const photo of plan.photos) {
    const bytes = fs.readFileSync(photo.srcPath);
    let row = await store.findByHash(photo.contentHash);

    if (!row) {
      const created = await store.insertPending({
        content_hash: photo.contentHash,
        byte_size: photo.byteSize,
        mime_type: photo.mimeType,
        object_key: photo.objectKey,
        original_filename: photo.originalFilename,
        captured_at: photo.capturedAt,
        device_id: plan.deviceId,
        state: 'pending',
      });
      row = created.row ?? (await store.findByHash(photo.contentHash));
      if (!row) {
        throw new Error(`E_STORE: insert did not yield a visible row for ${photo.contentHash.slice(0, 12)}`);
      }
      ctx.stats.inserted += 1;
      ctx.journal.append('insert', { id: row.id, hash: photo.contentHash, size: photo.byteSize });
      ctx.kill('after-insert');
    }

    if (row.state !== 'pending') continue;

    // Crash window: bytes uploaded but the row never left `pending`. The object
    // being present at the right size means there is nothing to re-send.
    const head = await store.headObject(photo.objectKey);
    if (head.exists && head.size === photo.byteSize) {
      ctx.stats.skippedUpload += 1;
      ctx.journal.append('upload-skipped-object-present', { key: photo.objectKey });
    } else {
      await store.uploadObject({ key: photo.objectKey, bytes, mimeType: photo.mimeType });
      ctx.stats.uploaded += 1;
      ctx.journal.append('upload-bytes', { key: photo.objectKey, size: photo.byteSize });
      ctx.kill('after-upload-bytes');
    }

    const marked = await store.markState({
      id: row.id,
      from: 'pending',
      patch: { state: 'uploaded' },
      actor: 'producer',
    });
    ctx.journal.append('mark-uploaded', { id: row.id, ok: Boolean(marked) });
    ctx.kill('after-mark-uploaded');
  }
}

async function completeOne({ store, row, ctx }) {
  let localPath = ctx.written[row.content_hash] ?? null;
  let verified = Boolean(
    localPath && fs.existsSync(localPath) && sha256File(localPath) === row.content_hash,
  );

  if (verified) ctx.stats.repaired += 1;

  if (!verified) {
    const bytes = await store.downloadObject(row.object_key);
    ctx.stats.bytesDownloaded += bytes.length;
    ctx.kill('after-download');

    const actual = sha256Hex(bytes);
    if (actual !== row.content_hash) {
      throw new StoreError({
        code: 'E_HASH_MISMATCH',
        detail: `object ${row.object_key} hashed ${actual}, expected ${row.content_hash}`,
      });
    }
    ctx.stats.verified += 1;
    ctx.kill('after-verify');

    const name = sanitizeFilename({
      originalFilename: row.original_filename,
      contentHash: row.content_hash,
      mimeType: row.mime_type,
    });
    localPath = ctx.writeOutbox(name, bytes, row.content_hash);
    ctx.stats.downloaded += 1;
    ctx.kill('after-write-file');
  }

  // Invariant I2: the object may only go once the local file has been re-hashed.
  if (row.state === 'uploaded') {
    const marked = await store.markState({
      id: row.id,
      from: 'uploaded',
      patch: { state: 'downloaded' },
      actor: 'consumer',
    });
    ctx.kill('after-mark-downloaded');
    if (marked) {
      row = { ...row, state: 'downloaded' };
    } else {
      ctx.stats.casLost += 1;
      row = await store.getRow(row.id);
    }
  }

  if (!row || row.state !== 'downloaded') return;

  const head = await store.headObject(row.object_key);
  if (head.exists) {
    await store.deleteObject(row.object_key);
    ctx.kill('after-delete-object');
  }

  const purged = await store.markState({
    id: row.id,
    from: 'downloaded',
    patch: { state: 'purged', purged_reason: 'synced' },
    actor: 'consumer',
  });
  if (!purged) throw new Error(`E_STATE: could not purge ${row.id} after deleting ${row.object_key}`);
  ctx.stats.purged += 1;
  ctx.journal.append('purged', { id: row.id, key: row.object_key, local: localPath });
}

async function consume({ store, ctx }) {
  for (let pass = 0; pass < 4; pass += 1) {
    // Repair first: a `downloaded` row whose object survived a crash is the case
    // where deleting without checking would lose the photo on the other side.
    const rows = [...(await store.listByState('downloaded')), ...(await store.listByState('uploaded'))];
    if (rows.length === 0) return;
    for (const row of rows) await completeOne({ store, row, ctx });
  }
  const left = [...(await store.listByState('downloaded')), ...(await store.listByState('uploaded'))];
  if (left.length > 0) throw new Error(`E_STATE: ${left.length} row(s) still in flight after 4 passes`);
}

async function checkZeroResidue({ store, plan, ctx }) {
  const problems = [];

  for (const state of ['pending', 'uploaded', 'downloaded']) {
    const rows = await store.listByState(state);
    if (rows.length > 0) problems.push(`${rows.length} row(s) still in state ${state}`);
  }

  for (const photo of plan.photos) {
    const head = await store.headObject(photo.objectKey);
    if (head.exists) problems.push(`object still in the bucket: ${photo.objectKey}`);

    const row = await store.findByHash(photo.contentHash);
    if (!row) problems.push(`no row for ${photo.contentHash.slice(0, 12)}`);
    else if (row.state !== 'purged') problems.push(`row is ${row.state}, expected purged`);

    const local = ctx.written[photo.contentHash];
    if (!local) problems.push(`no local copy recorded for ${photo.contentHash.slice(0, 12)}`);
    else if (!fs.existsSync(local)) problems.push(`local file missing: ${local}`);
    else if (sha256File(local) !== photo.contentHash) problems.push(`local file drifted: ${local}`);
  }

  return problems;
}

async function runCycle({ store, runDir, count, seedSuffix, killAt }) {
  fs.mkdirSync(runDir, { recursive: true });

  const planFile = path.join(runDir, 'plan.json');
  let plan = readJson(planFile, null);
  if (plan && plan.ownerId !== store.userId) {
    throw new Error(
      `E_OWNER_MISMATCH: this workspace belongs to ${plan.ownerId}, but the session is ${store.userId}`,
    );
  }
  if (!plan) {
    plan = createPlan({
      runDir,
      count,
      seed: `${new Date().toISOString()}-${seedSuffix}`,
      ownerId: store.userId,
    });
    writeJsonAtomic(planFile, plan);
  }

  const stateFile = path.join(runDir, 'state.json');
  const state = readJson(stateFile, { written: {} });
  const journal = new Journal(path.join(runDir, 'journal.jsonl'));
  const outbox = path.join(runDir, 'outbox');
  const kill = makeKill(killAt);

  const ctx = {
    stats: {
      inserted: 0,
      uploaded: 0,
      skippedUpload: 0,
      downloaded: 0,
      verified: 0,
      repaired: 0,
      purged: 0,
      casLost: 0,
      bytesDownloaded: 0,
    },
    journal,
    outbox,
    kill,
    written: { ...(state.written ?? {}) },
    save() {
      writeJsonAtomic(stateFile, { written: ctx.written });
    },
    writeOutbox(name, bytes, hash) {
      const file = writeOutboxFile(outbox, name, bytes, hash);
      ctx.written[hash] = file;
      ctx.save();
      return file;
    },
  };

  await produce({ store, plan, ctx });
  await consume({ store, ctx });

  return { plan, stats: ctx.stats, problems: await checkZeroResidue({ store, plan, ctx }), outbox };
}

// ------------------------------------------------------------------- reporting

const mib = (bytes) => `${(bytes / (1024 * 1024)).toFixed(1)} MiB`;

function reportCycle(cycle, { plan, stats, problems, outbox }) {
  console.log(`\ncycle ${cycle} — ${plan.photos.length} photos, owner ${plan.ownerId}`);
  console.log(
    `  produce: ${stats.inserted} inserted, ${stats.uploaded} uploaded, `
    + `${stats.skippedUpload} already in the bucket`,
  );
  console.log(
    `  consume: ${stats.downloaded} downloaded, ${stats.verified} verified, ${stats.repaired} reused, `
    + `${stats.purged} purged, ${stats.casLost} CAS races, ${mib(stats.bytesDownloaded)}`,
  );
  console.log(`  outbox:  ${outbox}`);
  if (problems.length === 0) {
    console.log('  residue: none — no objects, no rows in flight, every local file matches its hash');
  } else {
    console.log(`  residue: ${problems.length} problem(s)`);
    for (const problem of problems) console.log(`    - ${problem}`);
  }
}

// A StoreError already opens with its own code and status, so do not repeat it:
// "E_SCHEMA (HTTP 404): …", not "E_SCHEMA: E_SCHEMA (HTTP 404): …".
function describe(err) {
  const message = String(err?.message ?? '');
  if (!err?.code) return `${err?.name ?? 'Error'}: ${message}`;
  const coded = `${err.code}${err.status ? ` (HTTP ${err.status})` : ''}`;
  if (message === coded || message.startsWith(`${coded}: `)) return message;
  return `${err.code}: ${message}`;
}

const lastLine = (text) =>
  String(text ?? '')
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean)
    .pop()
    ?.slice(0, 220) ?? '';

// --------------------------------------------------------------------- targets

async function openStore(target, { baseDir }) {
  if (target === 'sim') {
    const store = createSimStore({ dir: path.join(baseDir, 'sim') });
    await store.signIn({ email: 'owner@loopcheck.invalid', password: 'loopcheck-password' });
    return store;
  }

  // Setup problems stop here, before the first photo: a placeholder .env value
  // is E_CONFIG, a project without the schema is E_SCHEMA (docs/PROTOCOL.md §7).
  const creds = preflightEnv({ target, env: process.env });
  const store = createSupabaseStore(creds);
  await store.signIn();
  await preflightBackend(store, { url: creds.url });
  return store;
}

// -------------------------------------------------------------- crash matrix

function runKillMatrix({ target, baseDir, count }) {
  const root = path.join(baseDir, 'kill-matrix');
  fs.rmSync(root, { recursive: true, force: true });

  const results = [];
  for (const label of KILL_POINTS) {
    const dir = path.join(root, label);
    const common = ['--target', target, '--count', String(count), '--cycles', '1', '--workdir', dir];

    const first = spawnSync(process.execPath, [SELF, ...common, '--fresh', '--kill-at', label], {
      encoding: 'utf8',
    });
    const second = spawnSync(process.execPath, [SELF, ...common], { encoding: 'utf8' });

    results.push({
      label,
      killed: first.status === 137,
      resumed: second.status === 0,
      detail: second.status === 0 ? '' : lastLine(second.stderr) || lastLine(second.stdout),
    });
  }

  const width = Math.max(...KILL_POINTS.map((label) => label.length));
  console.log(`\nkill/resume matrix — target=${target}, ${count} photos per crash window`);
  let failures = 0;
  for (const result of results) {
    const ok = result.killed && result.resumed;
    if (!ok) failures += 1;
    console.log(
      `  ${ok ? 'ok  ' : 'FAIL'} ${result.label.padEnd(width)}  `
      + `killed=${result.killed ? 'yes' : 'no '}  resumed=${result.resumed ? 'yes' : 'no '}`
      + `${result.detail ? `  ${result.detail}` : ''}`,
    );
  }
  console.log(
    `  ${results.length - failures}/${results.length} crash windows recovered with zero residue`,
  );
  return failures === 0 ? 0 : 1;
}

// ------------------------------------------------------------------------ main

async function main(argv) {
  const args = parseArgs(argv);
  if (args.help) {
    console.log(usage());
    return 0;
  }

  const target = String(args.target ?? 'sim');
  if (!['sim', 'live', 'local'].includes(target)) throw new Error(`E_USAGE: unknown --target ${target}`);

  const count = toInt(args.count, 7);
  const cycles = toInt(args.cycles, 2);
  const baseDir = path.resolve(String(args.workdir ?? path.join(os.tmpdir(), 'loopcheck')));
  const killAt = args.killAt ? String(args.killAt) : null;

  if (killAt && !KILL_POINTS.includes(killAt)) {
    throw new Error(`E_USAGE: unknown --kill-at ${killAt} (one of ${KILL_POINTS.join(', ')})`);
  }
  if (args.fresh) fs.rmSync(baseDir, { recursive: true, force: true });
  fs.mkdirSync(baseDir, { recursive: true });

  if (args.killEach) return runKillMatrix({ target, baseDir, count });

  const store = await openStore(target, { baseDir });
  console.log(`loopcheck — target=${target} workspace=${baseDir} owner=${store.userId}`);

  let failures = 0;
  for (let cycle = 1; cycle <= cycles; cycle += 1) {
    const runDir = path.join(baseDir, `cycle-${cycle}`);
    try {
      const result = await runCycle({ store, runDir, count, seedSuffix: `c${cycle}`, killAt });
      reportCycle(cycle, result);
      if (result.problems.length > 0) failures += 1;
    } catch (err) {
      failures += 1;
      console.error(`cycle ${cycle} FAILED: ${describe(err)}`);
    }
  }

  console.log(
    failures === 0
      ? `\nPASS — ${cycles} cycle(s), zero residue`
      : `\nFAIL — ${failures} of ${cycles} cycle(s) left work behind`,
  );
  return failures === 0 ? 0 : 1;
}

main(process.argv.slice(2))
  .then((code) => {
    process.exitCode = code;
  })
  .catch((err) => {
    console.error(`FAILED ${describe(err)}`);
    process.exitCode = 1;
  });
