import { describe, expect, test } from "bun:test";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import * as entry from "../index.js";
import { createVoiceCodexPlugin } from "../src/plugin.js";

describe("Magpie plugin entry", () => {
  test("exports only the plugin factory expected by the Magpie loader", () => {
    expect(Object.keys(entry)).toEqual(["VoiceCodexPlugin"]);
    expect(typeof entry.VoiceCodexPlugin).toBe("function");
  });

  test("exposes the three voice_codex tools with JSON Schema arguments", async () => {
    const root = await mkdtemp(path.join(os.tmpdir(), "voice-codex-plugin-test-"));
    try {
      const plugin = await createVoiceCodexPlugin({
        stateDir: path.join(root, "state"),
        runner: {
          async start() {
            throw new Error("not started");
          },
          async cleanup() {}
        }
      });
      expect(Object.keys(plugin.tool).sort()).toEqual([
        "voice_codex_cancel",
        "voice_codex_get",
        "voice_codex_start"
      ]);
      expect(plugin.tool.voice_codex_start.args.required).toEqual(["requestId", "prompt", "history"]);
      expect(plugin.tool.voice_codex_start.args.properties.requestId.type).toBe("string");
      expect(plugin.tool.voice_codex_start.args.properties.prompt.type).toBe("string");
      expect(plugin.tool.voice_codex_start.args.properties.history.type).toBe("array");
      expect(plugin.tool.voice_codex_start.args.properties.history.items.properties.user.type).toBe("string");
      expect(plugin.tool.voice_codex_start.args.properties.history.items.properties.assistant.type).toBe("string");
      expect(plugin.tool.voice_codex_get.args.required).toEqual(["requestId"]);
      expect(plugin.tool.voice_codex_cancel.args.required).toEqual(["requestId"]);
      expect(Object.hasOwn(plugin.tool.voice_codex_get.args.properties, "jobId")).toBe(false);
      const packageJson = JSON.parse(await readFile(new URL("../package.json", import.meta.url), "utf8"));
      expect(packageJson.name).toBe("voice-codex");
    } finally {
      await rm(root, { recursive: true, force: true });
    }
  });
});
