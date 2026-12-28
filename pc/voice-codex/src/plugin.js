import { createJobManager } from "./job-manager.js";

const START_ARGS = {
  type: "object",
  additionalProperties: false,
  properties: {
    requestId: {
      type: "string",
      minLength: 1,
      maxLength: 128,
      pattern: "^[A-Za-z0-9._:-]{1,128}$",
      description: "Idempotency key. Reusing it with the same prompt and history returns the existing task."
    },
    prompt: {
      type: "string",
      minLength: 1,
      maxLength: 10000,
      description: "Spoken request for the background PC Codex task."
    },
    history: {
      type: "array",
      maxItems: 20,
      description: "Prior conversation turns, oldest first.",
      items: {
        type: "object",
        additionalProperties: false,
        properties: {
          user: {
            type: "string",
            minLength: 1,
            maxLength: 4000
          },
          assistant: {
            type: "string",
            maxLength: 4000
          }
        },
        required: ["user", "assistant"]
      }
    }
  },
  required: ["requestId", "prompt", "history"]
};

const TARGET_ARGS = {
  type: "object",
  additionalProperties: false,
  properties: {
    requestId: {
      type: "string",
      minLength: 1,
      maxLength: 128,
      pattern: "^[A-Za-z0-9._:-]{1,128}$",
      description: "The requestId supplied to voice_codex_start."
    }
  },
  required: ["requestId"]
};

export async function createVoiceCodexPlugin(options = {}) {
  const manager = await createJobManager(options);
  return {
    tool: {
      voice_codex_start: {
        description:
          "Start or queue a background, windowless PC Codex voice task using group/global-voice-helper.",
        args: START_ARGS,
        async execute(args) {
          return manager.start(args);
        }
      },
      voice_codex_get: {
        description: "Get the current status and result of a PC Codex voice task.",
        args: TARGET_ARGS,
        async execute(args) {
          return manager.get(args);
        }
      },
      voice_codex_cancel: {
        description: "Cancel a queued or running PC Codex voice task and terminate its process tree.",
        args: TARGET_ARGS,
        async execute(args) {
          return manager.cancel(args);
        }
      }
    }
  };
}
