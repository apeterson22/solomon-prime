import { describe, expect, it } from "vitest";
import { shortenText } from "./text-format.js";

describe("shortenText", () => {
  it("returns original text when it fits", () => {
    expect(shortenText("solomonprime", 16)).toBe("solomonprime");
  });

  it("truncates and appends ellipsis when over limit", () => {
    expect(shortenText("solomonprime-status-output", 10)).toBe("solomonprime-…");
  });

  it("counts multi-byte characters correctly", () => {
    expect(shortenText("hello🙂world", 7)).toBe("hello🙂…");
  });
});
