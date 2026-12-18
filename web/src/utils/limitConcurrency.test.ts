import { describe, expect, test } from "vitest";
import { createLimiter } from "./limitConcurrency";

function deferred() {
  let resolve!: () => void;
  const promise = new Promise<void>((done) => {
    resolve = done;
  });
  return { promise, resolve };
}

const settle = () => new Promise((done) => setTimeout(done, 0));

describe("createLimiter", () => {
  test("runs at most the limit at once, in arrival order, and frees the slot after a failure", async () => {
    const run = createLimiter(2);
    const gates = [deferred(), deferred(), deferred(), deferred()];
    const started: number[] = [];
    const tasks = gates.map((gate, index) =>
      run(async () => {
        started.push(index);
        await gate.promise;
        if (index === 0) throw new Error("boom");
        return index;
      }).catch((error: Error) => error.message),
    );
    await settle();
    expect(started).toEqual([0, 1]);
    gates[0].resolve();
    await settle();
    expect(started).toEqual([0, 1, 2]);
    gates.forEach((gate) => gate.resolve());
    expect(await Promise.all(tasks)).toEqual(["boom", 1, 2, 3]);
  });

  test("a task aborted while waiting never starts and does not hold a slot", async () => {
    const run = createLimiter(1);
    const gate = deferred();
    const started: string[] = [];
    const first = run(() => gate.promise);
    const controller = new AbortController();
    const aborted = run(async () => started.push("aborted"), controller.signal);
    const last = run(async () => started.push("last"));
    controller.abort();
    await expect(aborted).rejects.toMatchObject({ name: "AbortError" });
    gate.resolve();
    await Promise.all([first, last]);
    expect(started).toEqual(["last"]);
    await expect(run(async () => "again")).resolves.toBe("again");
  });
});
