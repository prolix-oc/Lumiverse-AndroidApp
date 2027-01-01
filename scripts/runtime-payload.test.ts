import { expect, test } from "bun:test";
import { existsSync, mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

test("Android runtime payload upgrades reclaim old files and recover from interrupted extracts", () => {
  const bundledJdk = "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin";
  const javaBin = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, "bin") : existsSync(bundledJdk) ? bundledJdk : "";
  const output = mkdtempSync(join(tmpdir(), "lumiverse-runtime-payload-"));
  try {
    const compile = Bun.spawnSync([join(javaBin, "javac"), "--release", "8", "-Xlint:-options", "-d", output,
      join(import.meta.dir, "../android/src/chat/lumiverse/prototype/RuntimePayload.java"),
      join(import.meta.dir, "../android/tests/RuntimePayloadCheck.java")]);
    expect(compile.stderr.toString()).toBe("");
    expect(compile.exitCode).toBe(0);
    const check = Bun.spawnSync([join(javaBin, "java"), "-cp", output, "chat.lumiverse.prototype.RuntimePayloadCheck", output]);
    expect(check.stderr.toString()).toBe("");
    expect(check.exitCode).toBe(0);
  } finally { rmSync(output, { recursive: true, force: true }); }
});
