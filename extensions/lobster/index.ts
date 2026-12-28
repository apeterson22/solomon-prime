import type {
  AnyAgentTool,
  SolomonPrimePluginApi,
  SolomonPrimePluginToolFactory,
} from "../../src/plugins/types.js";
import { createLobsterTool } from "./src/lobster-tool.js";

export default function register(api: SolomonPrimePluginApi) {
  api.registerTool(
    ((ctx) => {
      if (ctx.sandboxed) {
        return null;
      }
      return createLobsterTool(api) as AnyAgentTool;
    }) as SolomonPrimePluginToolFactory,
    { optional: true },
  );
}
