import { existsSync } from "node:fs";
import path from "node:path";
import { expect, it } from "vitest";
import config from "../../next.config.mjs";

it("resolves the same next-intl request module in Webpack and Turbopack", () => {
  const key = "next-intl/config";
  const request = "./src/i18n/request.ts";
  const webpack = config.webpack!;
  const input = { context: process.cwd(), resolve: { alias: { existing: "./existing" } } };
  const result = webpack(input, {} as Parameters<typeof webpack>[1]);

  expect(config.turbopack?.resolveAlias?.[key]).toBe(request);
  expect(result.resolve.alias.existing).toBe("./existing");
  expect(result.resolve.alias[key]).toBe(path.resolve(request));
  expect(existsSync(result.resolve.alias[key])).toBe(true);
});
