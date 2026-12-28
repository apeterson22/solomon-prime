import path from "node:path";
import { describe, expect, it } from "vitest";
import { formatCliCommand } from "./command-format.js";
import { applyCliProfileEnv, parseCliProfileArgs } from "./profile.js";

describe("parseCliProfileArgs", () => {
  it("leaves gateway --dev for subcommands", () => {
    const res = parseCliProfileArgs([
      "node",
      "solomonprime",
      "gateway",
      "--dev",
      "--allow-unconfigured",
    ]);
    if (!res.ok) {
      throw new Error(res.error);
    }
    expect(res.profile).toBeNull();
    expect(res.argv).toEqual(["node", "solomonprime", "gateway", "--dev", "--allow-unconfigured"]);
  });

  it("still accepts global --dev before subcommand", () => {
    const res = parseCliProfileArgs(["node", "solomonprime", "--dev", "gateway"]);
    if (!res.ok) {
      throw new Error(res.error);
    }
    expect(res.profile).toBe("dev");
    expect(res.argv).toEqual(["node", "solomonprime", "gateway"]);
  });

  it("parses --profile value and strips it", () => {
    const res = parseCliProfileArgs(["node", "solomonprime", "--profile", "work", "status"]);
    if (!res.ok) {
      throw new Error(res.error);
    }
    expect(res.profile).toBe("work");
    expect(res.argv).toEqual(["node", "solomonprime", "status"]);
  });

  it("rejects missing profile value", () => {
    const res = parseCliProfileArgs(["node", "solomonprime", "--profile"]);
    expect(res.ok).toBe(false);
  });

  it.each([
    ["--dev first", ["node", "solomonprime", "--dev", "--profile", "work", "status"]],
    ["--profile first", ["node", "solomonprime", "--profile", "work", "--dev", "status"]],
  ])("rejects combining --dev with --profile (%s)", (_name, argv) => {
    const res = parseCliProfileArgs(argv);
    expect(res.ok).toBe(false);
  });
});

describe("applyCliProfileEnv", () => {
  it("fills env defaults for dev profile", () => {
    const env: Record<string, string | undefined> = {};
    applyCliProfileEnv({
      profile: "dev",
      env,
      homedir: () => "/home/peter",
    });
    const expectedStateDir = path.join(path.resolve("/home/peter"), ".solomonprime-dev");
    expect(env.SOLOMONPRIME_PROFILE).toBe("dev");
    expect(env.SOLOMONPRIME_STATE_DIR).toBe(expectedStateDir);
    expect(env.SOLOMONPRIME_CONFIG_PATH).toBe(path.join(expectedStateDir, "solomonprime.json"));
    expect(env.SOLOMONPRIME_GATEWAY_PORT).toBe("19001");
  });

  it("does not override explicit env values", () => {
    const env: Record<string, string | undefined> = {
      SOLOMONPRIME_STATE_DIR: "/custom",
      SOLOMONPRIME_GATEWAY_PORT: "19099",
    };
    applyCliProfileEnv({
      profile: "dev",
      env,
      homedir: () => "/home/peter",
    });
    expect(env.SOLOMONPRIME_STATE_DIR).toBe("/custom");
    expect(env.SOLOMONPRIME_GATEWAY_PORT).toBe("19099");
    expect(env.SOLOMONPRIME_CONFIG_PATH).toBe(path.join("/custom", "solomonprime.json"));
  });

  it("uses SOLOMONPRIME_HOME when deriving profile state dir", () => {
    const env: Record<string, string | undefined> = {
      SOLOMONPRIME_HOME: "/srv/solomonprime-home",
      HOME: "/home/other",
    };
    applyCliProfileEnv({
      profile: "work",
      env,
      homedir: () => "/home/fallback",
    });

    const resolvedHome = path.resolve("/srv/solomonprime-home");
    expect(env.SOLOMONPRIME_STATE_DIR).toBe(path.join(resolvedHome, ".solomonprime-work"));
    expect(env.SOLOMONPRIME_CONFIG_PATH).toBe(
      path.join(resolvedHome, ".solomonprime-work", "solomonprime.json"),
    );
  });
});

describe("formatCliCommand", () => {
  it.each([
    {
      name: "no profile is set",
      cmd: "solomonprime doctor --fix",
      env: {},
      expected: "solomonprime doctor --fix",
    },
    {
      name: "profile is default",
      cmd: "solomonprime doctor --fix",
      env: { SOLOMONPRIME_PROFILE: "default" },
      expected: "solomonprime doctor --fix",
    },
    {
      name: "profile is Default (case-insensitive)",
      cmd: "solomonprime doctor --fix",
      env: { SOLOMONPRIME_PROFILE: "Default" },
      expected: "solomonprime doctor --fix",
    },
    {
      name: "profile is invalid",
      cmd: "solomonprime doctor --fix",
      env: { SOLOMONPRIME_PROFILE: "bad profile" },
      expected: "solomonprime doctor --fix",
    },
    {
      name: "--profile is already present",
      cmd: "solomonprime --profile work doctor --fix",
      env: { SOLOMONPRIME_PROFILE: "work" },
      expected: "solomonprime --profile work doctor --fix",
    },
    {
      name: "--dev is already present",
      cmd: "solomonprime --dev doctor",
      env: { SOLOMONPRIME_PROFILE: "dev" },
      expected: "solomonprime --dev doctor",
    },
  ])("returns command unchanged when $name", ({ cmd, env, expected }) => {
    expect(formatCliCommand(cmd, env)).toBe(expected);
  });

  it("inserts --profile flag when profile is set", () => {
    expect(formatCliCommand("solomonprime doctor --fix", { SOLOMONPRIME_PROFILE: "work" })).toBe(
      "solomonprime --profile work doctor --fix",
    );
  });

  it("trims whitespace from profile", () => {
    expect(formatCliCommand("solomonprime doctor --fix", { SOLOMONPRIME_PROFILE: "  jbsolomonprime  " })).toBe(
      "solomonprime --profile jbsolomonprime doctor --fix",
    );
  });

  it("handles command with no args after solomonprime", () => {
    expect(formatCliCommand("solomonprime", { SOLOMONPRIME_PROFILE: "test" })).toBe(
      "solomonprime --profile test",
    );
  });

  it("handles pnpm wrapper", () => {
    expect(formatCliCommand("pnpm solomonprime doctor", { SOLOMONPRIME_PROFILE: "work" })).toBe(
      "pnpm solomonprime --profile work doctor",
    );
  });
});
