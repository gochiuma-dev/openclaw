import { describe, expect, it } from "vitest";
import type { OpenClawConfig } from "../../config/types.openclaw.js";
import { scopeAgentMediaModelConfig } from "./agent-media-model-scope.js";

const cfg = {
  agents: {
    defaults: { imageModel: { primary: "anthropic/claude-haiku-5-5" }, pdfModel: "a/pdf" },
    entries: {
      main: {},
      test: { imageModel: { primary: "local/nemochonk", fallbacks: ["local/gemma"] } },
      pdfonly: { pdfModel: "b/pdf" },
      blank: { imageModel: { primary: "  " } },
    },
  },
} as unknown as OpenClawConfig;

describe("scopeAgentMediaModelConfig", () => {
  it("projects the agent's own image model onto the defaults", () => {
    const scoped = scopeAgentMediaModelConfig(cfg, "test");
    expect(scoped?.agents?.defaults?.imageModel).toEqual({
      primary: "local/nemochonk",
      fallbacks: ["local/gemma"],
    });
    expect(scoped?.agents?.defaults?.pdfModel).toBe("a/pdf");
    expect(cfg.agents?.defaults?.imageModel).toEqual({ primary: "anthropic/claude-haiku-5-5" });
  });

  it("keeps the defaults for agents without their own setting", () => {
    expect(scopeAgentMediaModelConfig(cfg, "main")).toBe(cfg);
    expect(scopeAgentMediaModelConfig(cfg, "blank")).toBe(cfg);
    expect(scopeAgentMediaModelConfig(cfg, undefined)).toBe(cfg);
    expect(scopeAgentMediaModelConfig(cfg, "missing")).toBe(cfg);
  });

  it("scopes the PDF model independently", () => {
    const scoped = scopeAgentMediaModelConfig(cfg, "pdfonly");
    expect(scoped?.agents?.defaults?.pdfModel).toBe("b/pdf");
    expect(scoped?.agents?.defaults?.imageModel).toEqual({ primary: "anthropic/claude-haiku-5-5" });
  });
});
