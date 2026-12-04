// Preflight tests: no credentials, no network beyond a loopback stub.

import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';

import { exampleValueReason, preflightBackend, preflightEnv } from '../lib/preflight.mjs';
import { createSupabaseStore } from '../lib/store-supabase.mjs';
import { StoreError } from '../lib/errors.mjs';

const GOOD = {
  SUPABASE_URL: 'https://abcdefghijklmnopqrst.supabase.co',
  SUPABASE_PUBLISHABLE_KEY: 'sb_publishable_example123',
  SUPABASE_EMAIL: 'loopcheck@example.com',
  SUPABASE_PASSWORD: 'not-the-example',
};

const TOKEN = {
  access_token: 'access',
  refresh_token: 'refresh',
  expires_in: 3600,
  user: { id: '11111111-1111-1111-1111-111111111111' },
};

function caught(fn) {
  try {
    fn();
  } catch (err) {
    return err;
  }
  assert.fail('expected a throw');
}

async function caughtAsync(fn) {
  try {
    await fn();
  } catch (err) {
    return err;
  }
  assert.fail('expected a rejection');
}

const emptyDir = () => fs.mkdtempSync(path.join(os.tmpdir(), 'loopcheck-preflight-'));

async function withServer(handler, fn) {
  const server = http.createServer(handler);
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  try {
    return await fn(`http://127.0.0.1:${port}`);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
}

/** Answers the password grant, then whatever the caller says for REST. */
function stubProject(status, body) {
  return (req, res) => {
    if (req.url.startsWith('/auth/v1/token')) {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify(TOKEN));
      return;
    }
    res.writeHead(status, { 'Content-Type': 'application/json' });
    res.end(body);
  };
}

test('example values are recognised and real ones are not', () => {
  for (const value of [
    'REPLACE_ME',
    'replace-me',
    'your-project-ref',
    'https://your-project.supabase.co',
    'https://<ref>.supabase.co',
    '<token>',
    'xxx',
    'todo',
  ]) {
    assert.ok(exampleValueReason(value), `${value} should read as an example`);
  }
  for (const value of [
    'https://abcdefghijklmnopqrst.supabase.co',
    'sb_publishable_A9-bC_d',
    'loopcheck@example.com',
    'hunter2 with spaces',
  ]) {
    assert.equal(exampleValueReason(value), null, `${value} should read as real`);
  }
});

test('a filled environment passes through', () => {
  const creds = preflightEnv({ env: GOOD, target: 'live', cwd: emptyDir() });
  assert.equal(creds.url, GOOD.SUPABASE_URL);
  assert.equal(creds.apiKey, GOOD.SUPABASE_PUBLISHABLE_KEY);
  assert.equal(creds.apiKeyVar, 'SUPABASE_PUBLISHABLE_KEY');
  assert.equal(creds.email, GOOD.SUPABASE_EMAIL);
});

test('--target local may take the URL and key from the CLI', () => {
  const creds = preflightEnv({
    env: { SUPABASE_LOCAL_ANON_KEY: 'local-anon', SUPABASE_EMAIL: 'a@b.co', SUPABASE_PASSWORD: 'p' },
    target: 'local',
    cwd: emptyDir(),
  });
  assert.equal(creds.url, 'http://127.0.0.1:54321');
  assert.equal(creds.apiKeyVar, 'SUPABASE_LOCAL_ANON_KEY');
});

test('a placeholder password is named, never echoed', () => {
  const err = caught(() => preflightEnv({
    env: { ...GOOD, SUPABASE_PASSWORD: 'REPLACE_ME' },
    target: 'live',
    cwd: emptyDir(),
  }));
  assert.ok(err instanceof StoreError);
  assert.equal(err.code, 'E_CONFIG');
  assert.match(err.message, /SUPABASE_PASSWORD is still the example value/);
  assert.ok(!err.message.includes('REPLACE_ME'), 'the value itself must not be printed');
  assert.ok(!err.message.includes('SUPABASE_URL'), 'only the bad variable is named');
});

test('an unloaded .env is called out', () => {
  const dir = emptyDir();
  fs.writeFileSync(path.join(dir, '.env'), 'SUPABASE_URL=https://x.supabase.co\n');
  const err = caught(() => preflightEnv({ env: {}, target: 'live', cwd: dir }));
  assert.equal(err.code, 'E_CONFIG');
  assert.match(err.message, /exists but was not loaded/);
  assert.match(err.message, /--env-file=\.env/);
});

test('nothing set and no .env points at .env.example', () => {
  const err = caught(() => preflightEnv({ env: {}, target: 'live', cwd: emptyDir() }));
  assert.equal(err.code, 'E_CONFIG');
  assert.match(err.message, /copy \.env\.example to \.env/);
  assert.match(err.message, /--env-file=\.env/);
});

test('a healthy project passes the backend preflight', async () => {
  await withServer(stubProject(200, '[]'), async (url) => {
    const store = createSupabaseStore({
      url,
      apiKey: 'sb_publishable_test',
      email: 'a@b.co',
      password: 'p',
    });
    await store.signIn();
    assert.equal(await preflightBackend(store, { url }), true);
  });
});

test('a PostgREST 404 for public.photos becomes E_SCHEMA with the fix', async () => {
  const body = JSON.stringify({
    code: 'PGRST205',
    details: null,
    hint: null,
    message: "Could not find the table 'public.photos' in the schema cache",
  });
  await withServer(stubProject(404, body), async (url) => {
    const store = createSupabaseStore({
      url,
      apiKey: 'sb_publishable_test',
      email: 'a@b.co',
      password: 'p',
    });
    await store.signIn();
    const err = await caughtAsync(() => preflightBackend(store, { url }));
    assert.ok(err instanceof StoreError);
    assert.equal(err.code, 'E_SCHEMA');
    assert.equal(err.status, 404);
    assert.match(err.message, /setup\.sql/);
    assert.match(err.message, /verify\.sql/);
  });
});
