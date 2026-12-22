import { generateKeyPairSync, createVerify } from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import {
  buildFcmJwtAssertion,
  clearFcmRegistrationIfCurrent,
  loadFcmRegistration,
  registerFcmRegistration,
  resetFcmAccessTokenCacheForTest,
  resolveFcmServiceAccountFromEnv,
  sendFcmData,
  type FcmServiceAccount,
} from "./push-fcm.js";

const { privateKey, publicKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
const account: FcmServiceAccount = {
  projectId: "demo-project",
  clientEmail: "svc@demo-project.iam.gserviceaccount.com",
  privateKey: privateKey.export({ type: "pkcs8", format: "pem" }).toString(),
  tokenUri: "https://oauth2.googleapis.com/token",
};

function tempStateDir(): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), "fcm-store-"));
}

afterEach(() => resetFcmAccessTokenCacheForTest());

describe("push-fcm", () => {
  it("stores, reloads and clears only the failing token", () => {
    const stateDir = tempStateDir();
    registerFcmRegistration({
      nodeId: "n1",
      token: "tok-a",
      projectId: "demo-project",
      pairingGeneration: "g1",
      stateDir,
    });
    expect(loadFcmRegistration("n1", stateDir)?.token).toBe("tok-a");
    registerFcmRegistration({
      nodeId: "n1",
      token: "tok-b",
      projectId: "demo-project",
      pairingGeneration: "g1",
      stateDir,
    });
    expect(clearFcmRegistrationIfCurrent({ nodeId: "n1", token: "tok-a" }, stateDir)).toBe(false);
    expect(loadFcmRegistration("n1", stateDir)?.token).toBe("tok-b");
    expect(clearFcmRegistrationIfCurrent({ nodeId: "n1", token: "tok-b" }, stateDir)).toBe(true);
    expect(loadFcmRegistration("n1", stateDir)).toBeNull();
    expect(fs.statSync(path.join(stateDir, "push", "fcm-registrations.json")).mode & 0o077).toBe(0);
  });

  it("rejects malformed tokens and project ids", () => {
    const stateDir = tempStateDir();
    expect(() =>
      registerFcmRegistration({
        nodeId: "n",
        token: " ",
        projectId: "p",
        pairingGeneration: "g",
        stateDir,
      }),
    ).toThrow();
    expect(() =>
      registerFcmRegistration({
        nodeId: "n",
        token: "t",
        projectId: "../x",
        pairingGeneration: "g",
        stateDir,
      }),
    ).toThrow();
  });

  it("reads the service account without requiring a file", () => {
    const json = JSON.stringify({
      project_id: "demo-project",
      client_email: account.clientEmail,
      private_key: account.privateKey,
    });
    const resolved = resolveFcmServiceAccountFromEnv({ OPENCLAW_FCM_SERVICE_ACCOUNT_JSON: json });
    expect(resolved.ok && resolved.value.projectId).toBe("demo-project");
    expect(resolveFcmServiceAccountFromEnv({}).ok).toBe(false);
  });

  it("signs a verifiable RS256 assertion for the messaging scope", () => {
    const jwt = buildFcmJwtAssertion(account, 1_700_000_000);
    const [header, claims, signature] = jwt.split(".");
    const verifier = createVerify("RSA-SHA256");
    verifier.update(`${header}.${claims}`);
    expect(verifier.verify(publicKey, Buffer.from(signature!, "base64url"))).toBe(true);
    const body = JSON.parse(Buffer.from(claims!, "base64url").toString());
    expect(body).toMatchObject({
      iss: account.clientEmail,
      scope: "https://www.googleapis.com/auth/firebase.messaging",
      exp: 1_700_003_600,
    });
  });

  it("sends a high-priority data message and flags unregistered tokens", async () => {
    const calls: Array<{ url: string; body: string }> = [];
    let sendStatus = 200;
    const fetchImpl = (async (url: string, init: RequestInit) => {
      calls.push({ url, body: String(init.body) });
      if (url === account.tokenUri) {
        return new Response(JSON.stringify({ access_token: "at", expires_in: 3600 }), {
          status: 200,
        });
      }
      return sendStatus === 200
        ? new Response("{}", { status: 200 })
        : new Response(
            JSON.stringify({
              error: { status: "NOT_FOUND", details: [{ errorCode: "UNREGISTERED" }] },
            }),
            { status: 404 },
          );
    }) as typeof fetch;
    const registration = {
      nodeId: "n1",
      token: "tok",
      projectId: "demo-project",
      pairingGeneration: "g",
      updatedAtMs: 0,
    };

    const ok = await sendFcmData({
      account,
      registration,
      data: { type: "wake" },
      fetchImpl,
      nowMs: 1_700_000_000_000,
    });
    expect(ok).toEqual({ ok: true, status: 200 });
    const message = JSON.parse(calls[1]!.body).message;
    expect(message).toEqual({
      token: "tok",
      data: { type: "wake" },
      android: { priority: "HIGH", ttl: "30s" },
    });
    expect(calls[1]!.url).toBe("https://fcm.googleapis.com/v1/projects/demo-project/messages:send");

    sendStatus = 404;
    const gone = await sendFcmData({
      account,
      registration,
      data: { type: "wake" },
      fetchImpl,
      nowMs: 1_700_000_000_000,
    });
    expect(gone).toMatchObject({
      ok: false,
      status: 404,
      reason: "UNREGISTERED",
      unregistered: true,
    });
    // The OAuth token is cached across sends.
    expect(calls.filter((c) => c.url === account.tokenUri)).toHaveLength(1);
  });

  it("refuses to send across Firebase projects", async () => {
    const registration = {
      nodeId: "n1",
      token: "tok",
      projectId: "other",
      pairingGeneration: "g",
      updatedAtMs: 0,
    };
    const result = await sendFcmData({
      account,
      registration,
      data: {},
      fetchImpl: (() => {
        throw new Error("no fetch");
      }) as typeof fetch,
    });
    expect(result).toMatchObject({ ok: false, reason: "project-mismatch" });
  });
});
