import os from "node:os";
import path from "node:path";
import type { PluginRuntime } from "solomonprime/plugin-sdk";

export const msteamsRuntimeStub = {
  state: {
    resolveStateDir: (env: NodeJS.ProcessEnv = process.env, homedir?: () => string) => {
      const override = env.SOLOMONPRIME_STATE_DIR?.trim() || env.SOLOMONPRIME_STATE_DIR?.trim();
      if (override) {
        return override;
      }
      const resolvedHome = homedir ? homedir() : os.homedir();
      return path.join(resolvedHome, ".solomonprime");
    },
  },
} as unknown as PluginRuntime;
