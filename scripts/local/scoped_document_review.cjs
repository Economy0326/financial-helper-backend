// Exercise only the interactive document form of a freshly restored loopback database.
const fs = require("node:fs");
const assert = require("node:assert/strict");
const cases = process.argv.includes("--final-discovery")
  ? require("../evaluation/final-discovery-candidates.json")
  : require("../evaluation/scoped-document-review.json");
const [driver, origin, api] = process.argv.slice(2);
let step = "launch";

async function run() {
  for (const url of [origin, api]) {
    assert.equal(new URL(url).hostname, "127.0.0.1");
    assert.ok(!["", "3000", "8080"].includes(new URL(url).port));
  }
  const fixtureCookie = JSON.parse(fs.readFileSync(0, "utf8"));
  const browser = await require(driver).chromium.launch({
    executablePath: "C:/Program Files/Google/Chrome/Application/chrome.exe",
    args: ["--no-proxy-server", "--disable-background-networking", "--host-resolver-rules=EXCLUDE 127.0.0.1, MAP * ~NOTFOUND"],
  });
  try {
    const context = await browser.newContext();
    await context.addCookies([{...fixtureCookie, url:origin, httpOnly:true}]);
    const page = await context.newPage();
    page.setDefaultTimeout(30000);
    page.on("response", r => {
      if (r.url().startsWith(api + "/") && ["/session","/source-review/managed-documents","/policy-news/preview"].some(p=>new URL(r.url()).pathname.endsWith(p))) {
        console.log("UI HTTP", r.request().method(), new URL(r.url()).pathname, r.status());
      }
    });
    await page.goto(origin + "/document-management");
    const form = page.locator("main form").first();
    const field = form.getByLabel("공식문서 URL");
    const preview = form.getByRole("button", {name:"원문의 이용 조건과 본문 확인"});
    for (const doc of cases) {
      console.log("UI stage: candidate", new URL(doc.url).search);
      step = "admin form";
      await field.fill(doc.url);
      step = "preview";
      const response = page.waitForResponse(r => r.url().endsWith("/policy-news/preview") && r.request().method() === "POST");
      await preview.click();
      const result = await response;
      assert.equal(result.status(), 200);
      step = "preview integrity";
      const data = await result.json();
      assert.equal(data.reviewedEditionSha256, doc.edition);
      assert.equal(data.basisUrl, doc.url);
      assert.equal(data.organization, "금융위원회");
      for (const anchor of doc.anchors) assert.ok(data.text.includes(anchor), "preview scope: " + anchor);
      step = "confirm";
      await form.getByRole("button", {name:"미리보기에 원문의 적용 범위와 단서가 보존되었음을 확인했습니다"}).click();
      await form.getByRole("checkbox").check();
      // The product synchronously builds the complete generation. Its runtime request limit is 10 minutes.
      const registered = page.waitForResponse(r => r.url().endsWith("/managed-documents") && r.request().method() === "POST", {timeout:660000});
      step = "register";
      await form.getByRole("button", {name:"문서 등록하기"}).click();
      assert.ok((await registered).ok(), "isolated registration response");
      await form.getByText("등록 처리가 끝났습니다.", {exact:false}).waitFor();
      step = "duplicate";
      await field.fill(doc.url);
      const duplicate = page.waitForResponse(r => r.url().endsWith("/policy-news/preview") && r.request().method() === "POST");
      await preview.click();
      assert.equal((await duplicate).status(), 409);
      assert.equal(await form.getByRole("button", {name:"문서 등록하기"}).isDisabled(), true);
      console.log("VERIFIED admin preview, edition, registration and duplicate protection", new URL(doc.url).search);
    }
  } finally { await browser.close(); }
}
run().catch(e => {console.error("UI stage: failed", step, e.name); process.exitCode=1;});
