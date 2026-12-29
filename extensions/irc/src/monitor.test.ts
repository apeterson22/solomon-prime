import { describe, expect, it } from "vitest";
import { resolveIrcInboundTarget } from "./monitor.js";

describe("irc monitor inbound target", () => {
  it("keeps channel target for group messages", () => {
    expect(
      resolveIrcInboundTarget({
        target: "#solomonprime",
        senderNick: "alice",
      }),
    ).toEqual({
      isGroup: true,
      target: "#solomonprime",
      rawTarget: "#solomonprime",
    });
  });

  it("maps DM target to sender nick and preserves raw target", () => {
    expect(
      resolveIrcInboundTarget({
        target: "solomonprime-bot",
        senderNick: "alice",
      }),
    ).toEqual({
      isGroup: false,
      target: "alice",
      rawTarget: "solomonprime-bot",
    });
  });

  it("falls back to raw target when sender nick is empty", () => {
    expect(
      resolveIrcInboundTarget({
        target: "solomonprime-bot",
        senderNick: " ",
      }),
    ).toEqual({
      isGroup: false,
      target: "solomonprime-bot",
      rawTarget: "solomonprime-bot",
    });
  });
});
