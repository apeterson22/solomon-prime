import type { SolomonPrimeConfig } from "./config.js";

export function ensurePluginAllowlisted(
  cfg: SolomonPrimeConfig,
  pluginId: string,
): SolomonPrimeConfig {
  const allow = cfg.plugins?.allow;
  if (!Array.isArray(allow) || allow.includes(pluginId)) {
    return cfg;
  }
  return {
    ...cfg,
    plugins: {
      ...cfg.plugins,
      allow: [...allow, pluginId],
    },
  };
}
