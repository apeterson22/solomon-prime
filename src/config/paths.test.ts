import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { describe, expect, it } from "vitest";
import {
  resolveDefaultConfigCandidates,
  resolveConfigPathCandidate,
  resolveConfigPath,
  resolveOAuthDir,
  resolveOAuthPath,
  resolveStateDir,
} from "./paths.js";

describe("oauth paths", () => {
  it("prefers SOLOMONPRIME_OAUTH_DIR over SOLOMONPRIME_STATE_DIR", () => {
    const env = {
      SOLOMONPRIME_OAUTH_DIR: "/custom/oauth",
      SOLOMONPRIME_STATE_DIR: "/custom/state",
    } as NodeJS.ProcessEnv;

    expect(resolveOAuthDir(env, "/custom/state")).toBe(path.resolve("/custom/oauth"));
    expect(resolveOAuthPath(env, "/custom/state")).toBe(
      path.join(path.resolve("/custom/oauth"), "oauth.json"),
    );
  });

  it("derives oauth path from SOLOMONPRIME_STATE_DIR when unset", () => {
    const env = {
      SOLOMONPRIME_STATE_DIR: "/custom/state",
    } as NodeJS.ProcessEnv;

    expect(resolveOAuthDir(env, "/custom/state")).toBe(path.join("/custom/state", "credentials"));
    expect(resolveOAuthPath(env, "/custom/state")).toBe(
      path.join("/custom/state", "credentials", "oauth.json"),
    );
  });
});

describe("state + config path candidates", () => {
  async function withTempRoot(prefix: string, run: (root: string) => Promise<void>): Promise<void> {
    const root = await fs.mkdtemp(path.join(os.tmpdir(), prefix));
    try {
      await run(root);
    } finally {
      await fs.rm(root, { recursive: true, force: true });
    }
  }

  function expectSolomonPrimeHomeDefaults(env: NodeJS.ProcessEnv): void {
    const configuredHome = env.SOLOMONPRIME_HOME;
    if (!configuredHome) {
      throw new Error("SOLOMONPRIME_HOME must be set for this assertion helper");
    }
    const resolvedHome = path.resolve(configuredHome);
    expect(resolveStateDir(env)).toBe(path.join(resolvedHome, ".solomonprime"));

    const candidates = resolveDefaultConfigCandidates(env);
    expect(candidates[0]).toBe(path.join(resolvedHome, ".solomonprime", "solomonprime.json"));
  }

  it("uses SOLOMONPRIME_STATE_DIR when set", () => {
    const env = {
      SOLOMONPRIME_STATE_DIR: "/new/state",
    } as NodeJS.ProcessEnv;

    expect(resolveStateDir(env, () => "/home/test")).toBe(path.resolve("/new/state"));
  });

  it("uses SOLOMONPRIME_HOME for default state/config locations", () => {
    const env = {
      SOLOMONPRIME_HOME: "/srv/solomonprime-home",
    } as NodeJS.ProcessEnv;
    expectSolomonPrimeHomeDefaults(env);
  });

  it("prefers SOLOMONPRIME_HOME over HOME for default state/config locations", () => {
    const env = {
      SOLOMONPRIME_HOME: "/srv/solomonprime-home",
      HOME: "/home/other",
    } as NodeJS.ProcessEnv;
    expectSolomonPrimeHomeDefaults(env);
  });

  it("orders default config candidates in a stable order", () => {
    const home = "/home/test";
    const resolvedHome = path.resolve(home);
    const candidates = resolveDefaultConfigCandidates({} as NodeJS.ProcessEnv, () => home);
    const expected = [
      path.join(resolvedHome, ".solomonprime", "solomonprime.json"),
      path.join(resolvedHome, ".solomonprime", "clawdbot.json"),
      path.join(resolvedHome, ".solomonprime", "moldbot.json"),
      path.join(resolvedHome, ".solomonprime", "moltbot.json"),
      path.join(resolvedHome, ".clawdbot", "solomonprime.json"),
      path.join(resolvedHome, ".clawdbot", "clawdbot.json"),
      path.join(resolvedHome, ".clawdbot", "moldbot.json"),
      path.join(resolvedHome, ".clawdbot", "moltbot.json"),
      path.join(resolvedHome, ".moldbot", "solomonprime.json"),
      path.join(resolvedHome, ".moldbot", "clawdbot.json"),
      path.join(resolvedHome, ".moldbot", "moldbot.json"),
      path.join(resolvedHome, ".moldbot", "moltbot.json"),
      path.join(resolvedHome, ".moltbot", "solomonprime.json"),
      path.join(resolvedHome, ".moltbot", "clawdbot.json"),
      path.join(resolvedHome, ".moltbot", "moldbot.json"),
      path.join(resolvedHome, ".moltbot", "moltbot.json"),
    ];
    expect(candidates).toEqual(expected);
  });

  it("prefers ~/.solomonprime when it exists and legacy dir is missing", async () => {
    await withTempRoot("solomonprime-state-", async (root) => {
      const newDir = path.join(root, ".solomonprime");
      await fs.mkdir(newDir, { recursive: true });
      const resolved = resolveStateDir({} as NodeJS.ProcessEnv, () => root);
      expect(resolved).toBe(newDir);
    });
  });

  it("falls back to existing legacy state dir when ~/.solomonprime is missing", async () => {
    await withTempRoot("solomonprime-state-legacy-", async (root) => {
      const legacyDir = path.join(root, ".clawdbot");
      await fs.mkdir(legacyDir, { recursive: true });
      const resolved = resolveStateDir({} as NodeJS.ProcessEnv, () => root);
      expect(resolved).toBe(legacyDir);
    });
  });

  it("CONFIG_PATH prefers existing config when present", async () => {
    await withTempRoot("solomonprime-config-", async (root) => {
      const legacyDir = path.join(root, ".solomonprime");
      await fs.mkdir(legacyDir, { recursive: true });
      const legacyPath = path.join(legacyDir, "solomonprime.json");
      await fs.writeFile(legacyPath, "{}", "utf-8");

      const resolved = resolveConfigPathCandidate({} as NodeJS.ProcessEnv, () => root);
      expect(resolved).toBe(legacyPath);
    });
  });

  it("respects state dir overrides when config is missing", async () => {
    await withTempRoot("solomonprime-config-override-", async (root) => {
      const legacyDir = path.join(root, ".solomonprime");
      await fs.mkdir(legacyDir, { recursive: true });
      const legacyConfig = path.join(legacyDir, "solomonprime.json");
      await fs.writeFile(legacyConfig, "{}", "utf-8");

      const overrideDir = path.join(root, "override");
      const env = { SOLOMONPRIME_STATE_DIR: overrideDir } as NodeJS.ProcessEnv;
      const resolved = resolveConfigPath(env, overrideDir, () => root);
      expect(resolved).toBe(path.join(overrideDir, "solomonprime.json"));
    });
  });
});
