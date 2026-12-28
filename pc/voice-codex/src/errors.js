export class VoiceCodexError extends Error {
  constructor(code, message, details) {
    super(`${code}: ${message}`);
    this.name = "VoiceCodexError";
    this.code = code;
    if (details !== undefined) {
      this.details = details;
    }
  }
}

export function errorMessage(error) {
  if (error instanceof Error) {
    return error.message;
  }
  if (typeof error === "string") {
    return error;
  }
  return String(error);
}
