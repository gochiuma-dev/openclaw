// fork: Firebase Cloud Messaging wake transport for Android nodes.
//
// Android nodes otherwise keep two WebSockets open for the whole day so the Gateway can reach
// them; their keepalives wake the phone's radio every ~30s. With a registered FCM token the
// Gateway can instead send a high-priority data message ("wake") and wait for the node to
// reconnect, mirroring the iOS APNs background-wake path in nodes.wake.ts.
import { createSign } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { resolveStateDir } from "../config/state-dir.js";
import { writePrivateTextFileAtomicSync } from "./private-file-store.js";

export type FcmRegistration = {
  nodeId: string;
  token: string;
  /** Firebase project the token belongs to; must match the service account's project. */
  projectId: string;
  /** Pairing generation that registered the token; a re-paired node must register again. */
  pairingGeneration: string;
  updatedAtMs: number;
};

export type FcmServiceAccount = {
  projectId: string;
  clientEmail: string;
  privateKey: string;
  tokenUri: string;
};

export type FcmSendResult = {
  ok: boolean;
  status: number;
  reason?: string;
  /** FCM no longer accepts this token; the registration must be dropped. */
  unregistered?: boolean;
};

const STORE_FILE = "fcm-registrations.json";
const FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
const DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token";
const MAX_TOKEN_LENGTH = 4096;

function storePath(stateDir = resolveStateDir()): string {
  return path.join(stateDir, "push", STORE_FILE);
}

function readStore(stateDir?: string): Record<string, FcmRegistration> {
  try {
    const parsed = JSON.parse(fs.readFileSync(storePath(stateDir), "utf8")) as unknown;
    return parsed && typeof parsed === "object" ? (parsed as Record<string, FcmRegistration>) : {};
  } catch {
    return {};
  }
}

function writeStore(store: Record<string, FcmRegistration>, stateDir = resolveStateDir()): void {
  const file = storePath(stateDir);
  fs.mkdirSync(path.dirname(file), { recursive: true, mode: 0o700 });
  writePrivateTextFileAtomicSync(file, `${JSON.stringify(store, null, 2)}\n`, stateDir);
}

export function loadFcmRegistration(nodeId: string, stateDir?: string): FcmRegistration | null {
  const entry = readStore(stateDir)[nodeId];
  return entry && typeof entry.token === "string" && entry.token ? entry : null;
}

export function registerFcmRegistration(params: {
  nodeId: string;
  token: string;
  projectId: string;
  pairingGeneration: string;
  stateDir?: string;
  nowMs?: number;
}): FcmRegistration {
  const token = params.token.trim();
  const projectId = params.projectId.trim();
  if (!token || token.length > MAX_TOKEN_LENGTH) {
    throw new Error("invalid FCM token");
  }
  if (!/^[a-z0-9-]{1,64}$/.test(projectId)) {
    throw new Error("invalid Firebase project id");
  }
  const store = readStore(params.stateDir);
  const registration: FcmRegistration = {
    nodeId: params.nodeId,
    token,
    projectId,
    pairingGeneration: params.pairingGeneration,
    updatedAtMs: params.nowMs ?? Date.now(),
  };
  store[params.nodeId] = registration;
  writeStore(store, params.stateDir);
  return registration;
}

/** Removes the registration only if it is still the one that failed (a newer token survives). */
export function clearFcmRegistrationIfCurrent(
  registration: Pick<FcmRegistration, "nodeId" | "token">,
  stateDir?: string,
): boolean {
  const store = readStore(stateDir);
  if (store[registration.nodeId]?.token !== registration.token) {
    return false;
  }
  delete store[registration.nodeId];
  writeStore(store, stateDir);
  return true;
}

/**
 * Service account from OPENCLAW_FCM_SERVICE_ACCOUNT_FILE (path to the JSON key Firebase issues)
 * or OPENCLAW_FCM_SERVICE_ACCOUNT_JSON (its contents). Never logged.
 */
export function resolveFcmServiceAccountFromEnv(
  env: NodeJS.ProcessEnv = process.env,
): { ok: true; value: FcmServiceAccount } | { ok: false; error: string } {
  let raw = env.OPENCLAW_FCM_SERVICE_ACCOUNT_JSON?.trim();
  const file = env.OPENCLAW_FCM_SERVICE_ACCOUNT_FILE?.trim();
  if (!raw && file) {
    try {
      raw = fs.readFileSync(file, "utf8");
    } catch {
      return { ok: false, error: "FCM service account file is unreadable" };
    }
  }
  if (!raw) {
    return { ok: false, error: "FCM service account is not configured" };
  }
  try {
    const parsed = JSON.parse(raw) as Record<string, unknown>;
    const projectId = typeof parsed.project_id === "string" ? parsed.project_id : "";
    const clientEmail = typeof parsed.client_email === "string" ? parsed.client_email : "";
    const privateKey = typeof parsed.private_key === "string" ? parsed.private_key : "";
    const tokenUri =
      typeof parsed.token_uri === "string" && parsed.token_uri.startsWith("https://")
        ? parsed.token_uri
        : DEFAULT_TOKEN_URI;
    if (!projectId || !clientEmail || !privateKey) {
      return { ok: false, error: "FCM service account is missing fields" };
    }
    return { ok: true, value: { projectId, clientEmail, privateKey, tokenUri } };
  } catch {
    return { ok: false, error: "FCM service account is not valid JSON" };
  }
}

function base64Url(input: string | Buffer): string {
  return Buffer.from(input).toString("base64url");
}

/** Builds the RS256 JWT assertion for Google's OAuth 2.0 service-account flow. */
export function buildFcmJwtAssertion(account: FcmServiceAccount, nowSeconds: number): string {
  const header = base64Url(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const claims = base64Url(
    JSON.stringify({
      iss: account.clientEmail,
      scope: FCM_SCOPE,
      aud: account.tokenUri,
      iat: nowSeconds,
      exp: nowSeconds + 3600,
    }),
  );
  const signer = createSign("RSA-SHA256");
  signer.update(`${header}.${claims}`);
  return `${header}.${claims}.${base64Url(signer.sign(account.privateKey))}`;
}

type CachedAccessToken = { key: string; token: string; expiresAtMs: number };
let cachedAccessToken: CachedAccessToken | undefined;

async function fetchAccessToken(
  account: FcmServiceAccount,
  fetchImpl: typeof fetch,
  nowMs: number,
  signal?: AbortSignal,
): Promise<string> {
  const key = `${account.projectId}|${account.clientEmail}`;
  if (cachedAccessToken?.key === key && cachedAccessToken.expiresAtMs - 60_000 > nowMs) {
    return cachedAccessToken.token;
  }
  const response = await fetchImpl(account.tokenUri, {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion: buildFcmJwtAssertion(account, Math.floor(nowMs / 1000)),
    }).toString(),
    signal,
  });
  const body = (await response.json().catch(() => ({}))) as Record<string, unknown>;
  const token = typeof body.access_token === "string" ? body.access_token : "";
  if (!response.ok || !token) {
    throw new Error(`FCM OAuth token request failed (${response.status})`);
  }
  const expiresIn = typeof body.expires_in === "number" ? body.expires_in : 3600;
  cachedAccessToken = { key, token, expiresAtMs: nowMs + expiresIn * 1000 };
  return token;
}

/** Test hook: forget the cached OAuth access token. */
export function resetFcmAccessTokenCacheForTest(): void {
  cachedAccessToken = undefined;
}

/**
 * Sends a high-priority data-only message. Android delivers it to the app's
 * FirebaseMessagingService even in Doze, which may then start a foreground service.
 */
export async function sendFcmData(params: {
  account: FcmServiceAccount;
  registration: FcmRegistration;
  data: Record<string, string>;
  ttlSeconds?: number;
  fetchImpl?: typeof fetch;
  nowMs?: number;
  signal?: AbortSignal;
}): Promise<FcmSendResult> {
  const fetchImpl = params.fetchImpl ?? fetch;
  if (params.registration.projectId !== params.account.projectId) {
    return { ok: false, status: 0, reason: "project-mismatch" };
  }
  const accessToken = await fetchAccessToken(
    params.account,
    fetchImpl,
    params.nowMs ?? Date.now(),
    params.signal,
  );
  const response = await fetchImpl(
    `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(params.account.projectId)}/messages:send`,
    {
      method: "POST",
      headers: {
        authorization: `Bearer ${accessToken}`,
        "content-type": "application/json",
      },
      body: JSON.stringify({
        message: {
          token: params.registration.token,
          data: params.data,
          android: { priority: "HIGH", ttl: `${params.ttlSeconds ?? 30}s` },
        },
      }),
      signal: params.signal,
    },
  );
  if (response.ok) {
    return { ok: true, status: response.status };
  }
  const body = (await response.json().catch(() => ({}))) as {
    error?: { status?: string; message?: string; details?: Array<{ errorCode?: string }> };
  };
  const errorCode = body.error?.details?.find((d) => typeof d.errorCode === "string")?.errorCode;
  const reason = errorCode ?? body.error?.status ?? `http-${response.status}`;
  return {
    ok: false,
    status: response.status,
    reason,
    // FCM v1: UNREGISTERED (404) or INVALID_ARGUMENT for a malformed token.
    unregistered:
      errorCode === "UNREGISTERED" ||
      (response.status === 404 && body.error?.status === "NOT_FOUND"),
  };
}
