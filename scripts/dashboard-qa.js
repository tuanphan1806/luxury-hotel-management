// playwright-cli run-code --filename=scripts/dashboard-qa.js
async page => {
  const { origin, hostname } = new URL(page.url());
  if (!["localhost", "127.0.0.1"].includes(hostname)) throw Error("Open a local QA page first");
  const check = (ok, label) => { if (!ok) throw Error(label); };
  const gate = () => {
    let release;
    const ready = new Promise(resolve => { release = resolve; });
    return { ready, release };
  };
  const text = value => page.getByText(value, { exact: typeof value === "string" }).first();
  const wait = value => text(value).waitFor({ timeout: 10000 });
  const refresh = page.getByRole("button", { name: "Làm mới", exact: true });
  const payments = [gate(), gate()];
  let money = 0, summaries = 0, lists = 0;
  const intercept = async route => {
    const url = new URL(route.request().url());
    if (url.origin !== origin) return route.abort();
    const path = url.pathname;
    if (!path.startsWith("/backend_proxy/") && !path.startsWith("/catalog_proxy/")) return route.continue();
    const reply = data => route.fulfill({ json: { success: true, data } });
    const fail = () => route.fulfill({ status: 400, json: { success: false } });
    if (path.endsWith("/auth/refresh")) return route.fulfill({ json: { accessToken: "qa" } });
    if (path.endsWith("/readiness")) return route.fulfill({ json: { status: "UP" } });
    if (path.endsWith("/user/me")) return reply({ id: 1, username: "qa", type: "ADMIN" });
    if (path.endsWith("/operations/summary")) {
      summaries++;
      if (summaries === 3) return fail();
      return reply({ arrivalsToday: summaries === 1 ? 53 : 62, totalRooms: 86 });
    }
    if (path.endsWith("/operations/attention")) {
      lists++;
      if (lists === 1) return fail();
      return reply({ items: [], total: 0 });
    }
    if (path.endsWith("/statistics/money")) {
      const index = money++;
      if (payments[index]) await payments[index].ready;
      return reply({ totals: { totalIncome: index ? 822000 : 713000 } });
    }
    return reply([]);
  };
  await page.route("**/*", intercept);
  try {
    await page.goto(origin + "/dashboard", { waitUntil: "domcontentloaded" });
    await wait("53");
    await wait("Chưa tải được danh sách việc cần xử lý.");
    check(!await text("Không có việc tồn đọng").isVisible(), "Failed queue appeared empty");
    check(!await text("0 khẩn cấp").isVisible(), "Failed queue showed a zero count");
    check(await refresh.isDisabled(), "Refresh enabled during the initial read");
    payments[0].release();
    await wait(/713[.,\s]000/);

    const received = page.waitForResponse(r => r.url().endsWith("/api/operations/summary"));
    await refresh.click();
    await received;
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    check(await text("53").isVisible() && !await text("62").isVisible(), "Mixed refresh");
    payments[1].release();
    await wait(/822[.,\s]000/);
    await wait("62");
    await wait("Không có việc tồn đọng");

    await refresh.click();
    await wait("Chưa tải được tình trạng phòng.");
    check(!await text(/0 phòng vật lý/).isVisible(), "Failed summary turned into zero rooms");
    check(!await text("62").isVisible(), "Stale summary");
    check(money === 3 && summaries === 3 && lists === 3, "Unexpected number of reads");
    return { money, summaries, lists };
  } finally {
    for (const item of payments) item.release();
    await page.unroute("**/*", intercept);
  }
}
