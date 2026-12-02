import { describe, expect, test } from "vitest";
import { loadOptionalChunk, optionalChunkLoading } from "./optionalChunk";

describe("optional chunks", () => {
  test("loading is reported while the import is pending and not after it resolves", async () => {
    let resolve!: (value: string) => void;
    const pending = loadOptionalChunk(() => new Promise<string>((r) => (resolve = r)));
    expect(optionalChunkLoading()).toBe(true);
    resolve("chunk");
    await expect(pending).resolves.toBe("chunk");
    expect(optionalChunkLoading()).toBe(false);
  });

  test("a failed import still rejects to the caller, and is not reported as loading afterwards", async () => {
    await expect(loadOptionalChunk(() => Promise.reject(new Error("404")))).rejects.toThrow("404");
    expect(optionalChunkLoading()).toBe(false);
  });

  test("overlapping loads keep the flag up until the last one settles", async () => {
    let first!: () => void;
    let second!: () => void;
    const a = loadOptionalChunk(() => new Promise<void>((r) => (first = r)));
    const b = loadOptionalChunk(() => new Promise<void>((r) => (second = r)));
    first();
    await a;
    expect(optionalChunkLoading()).toBe(true);
    second();
    await b;
    expect(optionalChunkLoading()).toBe(false);
  });
});
