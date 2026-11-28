import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import {
  DREAM_DIARY_PROMPT_FILENAME,
  resolveNarrativeSystemPrompt,
} from "./dreaming-narrative.js";

const dirs: string[] = [];
async function workspace(): Promise<string> {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "dream-diary-prompt-"));
  dirs.push(dir);
  return dir;
}

afterEach(async () => {
  await Promise.all(dirs.splice(0).map((dir) => fs.rm(dir, { recursive: true, force: true })));
});

describe("resolveNarrativeSystemPrompt", () => {
  it("keeps the built-in voice without an override", async () => {
    expect(resolveNarrativeSystemPrompt(await workspace())).toContain(
      "You are keeping a dream diary",
    );
  });

  it("uses a workspace DREAM_DIARY.md override", async () => {
    const dir = await workspace();
    await fs.writeFile(path.join(dir, DREAM_DIARY_PROMPT_FILENAME), "\n日本語で書く。\n");
    expect(resolveNarrativeSystemPrompt(dir)).toBe("日本語で書く。");
  });

  it("ignores a blank override", async () => {
    const dir = await workspace();
    await fs.writeFile(path.join(dir, DREAM_DIARY_PROMPT_FILENAME), "  \n");
    expect(resolveNarrativeSystemPrompt(dir)).toContain("You are keeping a dream diary");
  });
});
