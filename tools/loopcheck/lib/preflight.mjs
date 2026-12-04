// Startup preflight for a live run.
//
// Both failures caught here otherwise surface as a raw API error in the middle
// of cycle 1: a .env value that is still the example, and a project where
// supabase/setup.sql never committed (the whole file is one transaction, so it
// is all or nothing). Nothing here touches a photo, and the only imports are
// node:fs and the shared error codes in docs/PROTOCOL.md §7.

import fs from 'node:fs';
import path from 'node:path';

import { StoreError } from './errors.mjs';

const LOCAL_URL = 'http://127.0.0.1:54321';
const SELF = 'tools/loopcheck/index.mjs';

// Values a person copies from .env.example and forgets to replace.
const WHOLE_VALUE_EXAMPLE = [
  /^replace[-_ ]?me$/i,
  /^change[-_ ]?me$/i,
  /^your[-_ ].*/i,
  /^<.*>$/,
  /^x{3,}$/i,
  /^\.{3}$/,
  /^todo$/i,
  /^tbd$/i,
];

const PART_OF_VALUE_EXAMPLE = /replace[-_ ]?me|your-project|<[^>]+>/i;

/** Why a value is not usable yet, or null when it is. Never returns the value. */
export function exampleValueReason(value) {
  const text = String(value ?? '').trim();
  if (text.length === 0) return 'is not set';
  if (WHOLE_VALUE_EXAMPLE.some((re) => re.test(text)) || PART_OF_VALUE_EXAMPLE.test(text)) {
    return 'is still the example value from .env.example';
  }
  return null;
}

function firstSet(env, names) {
  for (const name of names) {
    if (String(env[name] ?? '').trim().length > 0) return { name, value: env[name] };
  }
  return { name: names[0], value: env[names[0]] };
}

/** Same resolution as the store gets, so the message can name the variable. */
export function readCredentials(env = process.env, target = 'live') {
  const local = target === 'local';
  const key = firstSet(env, local
    ? ['SUPABASE_PUBLISHABLE_KEY', 'SUPABASE_LOCAL_ANON_KEY', 'SUPABASE_ANON_KEY']
    : ['SUPABASE_PUBLISHABLE_KEY', 'SUPABASE_ANON_KEY']);
  return {
    url: local ? String(env.SUPABASE_URL ?? '').trim() || LOCAL_URL : env.SUPABASE_URL,
    apiKey: key.value,
    apiKeyVar: key.name,
    email: env.SUPABASE_EMAIL,
    password: env.SUPABASE_PASSWORD,
  };
}

function envFileHint({ env, target, cwd }) {
  const anySet = [
    'SUPABASE_URL',
    'SUPABASE_PUBLISHABLE_KEY',
    'SUPABASE_ANON_KEY',
    'SUPABASE_LOCAL_ANON_KEY',
    'SUPABASE_EMAIL',
    'SUPABASE_PASSWORD',
  ].some((name) => String(env[name] ?? '').trim().length > 0);
  if (anySet) return [];

  const candidate = path.resolve(cwd, '.env');
  return [
    '',
    fs.existsSync(candidate)
      ? `${candidate} exists but was not loaded into the environment.`
      : `There is no ${candidate} yet (copy .env.example to .env and fill it in).`,
    'The harness has no dotenv loader — Node has to read the file:',
    `  node --env-file=.env ${SELF} --target ${target}`,
  ];
}

/**
 * Presence and placeholder check. Returns the credentials to hand to the store,
 * or throws one E_CONFIG that names every variable still needing attention.
 */
export function preflightEnv({ env = process.env, target = 'live', cwd = process.cwd() } = {}) {
  const creds = readCredentials(env, target);
  const problems = [];

  const report = (name, reason, hint) => {
    problems.push(`  ${name} ${reason}`);
    problems.push(`    -> ${hint}`);
  };

  const urlReason = exampleValueReason(creds.url);
  if (urlReason) {
    report('SUPABASE_URL', urlReason, 'Project Settings -> API -> Project URL (https://<ref>.supabase.co)');
  }

  const keyReason = exampleValueReason(creds.apiKey);
  if (keyReason) {
    report(creds.apiKeyVar, keyReason, 'Project Settings -> API -> the publishable key (sb_publishable_...)');
  }

  const emailReason = exampleValueReason(creds.email);
  if (emailReason) {
    report('SUPABASE_EMAIL', emailReason, 'the test user you added under Authentication -> Users');
  }

  const passwordReason = exampleValueReason(creds.password);
  if (passwordReason) {
    report(
      'SUPABASE_PASSWORD',
      passwordReason,
      "that test user's password (a user of the project, not your supabase.com login)",
    );
  }

  if (problems.length === 0) return creds;

  throw new StoreError({
    code: 'E_CONFIG',
    detail: [
      `the environment is not ready for --target ${target}:`,
      ...problems,
      ...envFileHint({ env, target, cwd }),
    ].join('\n'),
  });
}

/**
 * Read the one row the protocol needs. A missing table, a table this user may
 * not read, and an unreachable project each get their own next step instead of
 * "cycle 1 FAILED: E_UNKNOWN".
 */
export async function preflightBackend(store, { url = '' } = {}) {
  const host = String(url).replace(/^https?:\/\//i, '').split('/')[0];

  try {
    await store.keepAlive();
    return true;
  } catch (err) {
    const status = typeof err?.status === 'number' ? err.status : null;

    switch (err?.code) {
      case 'E_SCHEMA':
      case 'E_NOT_FOUND':
        throw new StoreError({
          code: 'E_SCHEMA',
          status,
          action: 'migrate',
          detail: [
            'public.photos is not in this project, so supabase/setup.sql never committed.',
            'The whole file is one begin; … commit; transaction: paste all of it into the',
            'SQL editor and run it until it says "Success. No rows returned".',
            'Then run supabase/verify.sql — 15 checks plus an all-pass summary row.',
          ].join('\n'),
        });

      case 'E_FORBIDDEN':
        throw new StoreError({
          code: 'E_FORBIDDEN',
          status,
          action: 'fail',
          detail: [
            'public.photos exists but refused the read for the signed-in user, so the',
            'table policies or grants are missing: setup.sql is only partly applied.',
            'Re-run all of supabase/setup.sql, then supabase/verify.sql.',
          ].join('\n'),
        });

      case 'E_UNREACHABLE':
      case 'E_PROJECT_PAUSED':
        throw new StoreError({
          code: err.code,
          status,
          retryable: true,
          action: err.action,
          maybePaused: true,
          detail: [
            `${host || 'the project'} did not answer. Check SUPABASE_URL, and that a free`,
            'project is not paused (Dashboard -> Settings -> resume), then run again.',
          ].join('\n'),
        });

      default:
        throw err;
    }
  }
}
