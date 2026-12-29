import { vi } from "vitest";
import { installChromeUserDataDirHooks } from "./chrome-user-data-dir.test-harness.js";

const chromeUserDataDir = { dir: "/tmp/solomonprime" };
installChromeUserDataDirHooks(chromeUserDataDir);

vi.mock("./chrome.js", () => ({
  isChromeCdpReady: vi.fn(async () => true),
  isChromeReachable: vi.fn(async () => true),
  launchSolomonPrimeChrome: vi.fn(async () => {
    throw new Error("unexpected launch");
  }),
  resolveSolomonPrimeUserDataDir: vi.fn(() => chromeUserDataDir.dir),
  stopSolomonPrimeChrome: vi.fn(async () => {}),
}));
