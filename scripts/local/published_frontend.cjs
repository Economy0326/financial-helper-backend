const assert = require("node:assert/strict");
const [driver, origin, api] = process.argv.slice(2);

async function verify() {
  const browser = await require(driver).chromium.launch({
    executablePath: "C:/Program Files/Google/Chrome/Application/chrome.exe",
    args: ["--disable-background-networking", "--no-proxy-server", "--host-resolver-rules=MAP localhost 127.0.0.1, EXCLUDE 127.0.0.1, MAP * ~NOTFOUND"],
  });
  try {
    const page = await browser.newPage({viewport: {width: 390, height: 844}});
    await page.goto(origin);
    await page.getByRole("link", {name: "공식 금융정보 찾기"}).first().waitFor();
    await page.goto(origin + "/official-documents");
    const link = page.locator("main article h2 a").first();
    await link.waitFor();
    const title = await link.evaluate(a => a.firstChild.textContent.trim());
    const url = await link.getAttribute("href");
    const field = page.getByLabel("문서 제목 검색");
    await field.fill("fixture-no-such-title-726");
    await field.press("Enter");
    await page.getByText("표시할 공식문서가 없어요.").waitFor();
    await page.goto(origin + "/official-search");
    await page.locator("#official-question").fill(title);
    const reply = page.waitForResponse(r => r.url() === api + "/official-documents/search" && r.request().method() === "POST");
    await page.locator("form[role=search] button").click();
    const response = await reply;
    assert.equal(response.status(), 200);
    const hits = await response.json();
    const hit = hits.find(h => h.document.url === url);
    assert(hit && hit.excerpts.length > 0);
    const card = page.locator("main article").filter({has: page.locator("h2 a[href=" + JSON.stringify(url) + "]")});
    await card.locator("summary").click();
    assert.deepEqual(await card.locator("blockquote").allTextContents(), hit.excerpts);
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
    const listing = api + "/official-documents?*";
    let release;
    const pending = new Promise(resolve => { release = resolve; });
    await page.route(listing, async route => { await pending; await route.abort("failed"); });
    await page.goto(origin + "/official-documents", {waitUntil:"domcontentloaded"});
    await page.getByText("문서를 불러오고 있어요.").waitFor();
    release();
    const retry = page.getByRole("button", {name:"다시 시도"});
    await retry.waitFor();
    await page.unroute(listing);
    await retry.click();
    await link.waitFor();
    console.log("VERIFIED restored mobile Frontend home, labelled search, empty list, real search, source excerpts, loading, network error and retry");
  } finally {
    await browser.close();
  }
}
verify().catch(error => {console.error(error.message); process.exitCode = 1;});
