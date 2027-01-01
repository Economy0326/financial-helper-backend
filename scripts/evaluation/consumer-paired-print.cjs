/* Replay only the saved report API from the closed campaign. Exercise the real print button. */
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const [driver, base, folder] = process.argv.slice(2);
const headers = {
  "Access-Control-Allow-Origin": base,
  "Access-Control-Allow-Credentials": "true",
  "Access-Control-Allow-Headers": "Content-Type,X-XSRF-TOKEN",
  "Access-Control-Allow-Methods": "GET,OPTIONS",
  "Access-Control-Expose-Headers": "X-XSRF-TOKEN",
  "X-XSRF-TOKEN": "fixture",
  "Cache-Control": "no-store",
};
async function main() {
  const files = fs.readdirSync(folder).filter(f => /^saved-\d+\.json$/.test(f));
  assert(files.length, "No saved report eligible for print");
  const browser = await require(driver).chromium.launch({
    executablePath: "C:/Program Files/Google/Chrome/Application/chrome.exe",
    args: ["--disable-background-networking","--no-proxy-server","--host-resolver-rules=EXCLUDE 127.0.0.1, MAP * ~NOTFOUND"],
  });
  const results = [];
  try {
    for (const file of files) {
      const report = JSON.parse(fs.readFileSync(path.join(folder,file),"utf8"));
      const endpoint = "/guidance/reports/"+report.summary.id;
      const ctx = await browser.newContext();
      try {
        const calls = [];
        await ctx.route("**/api/v1/**",async route => {
          const req = route.request();
          if (req.method()==="OPTIONS") return route.fulfill({status:204, headers});
          const target = new URL(req.url()).pathname.slice(7);
          calls.push(req.method()+" "+target);
          if (target==="/session") return route.fulfill({headers,json:{authenticated:true,provider:"NAVER",accountId:"00000000-0000-4000-8000-000000000001"}});
          if (target==="/source-review/managed-documents/access" && req.method()==="GET") return route.fulfill({headers,json:false});
          if (target===endpoint && req.method()==="GET") return route.fulfill({headers,json:report});
          return route.fulfill({status:403,headers});
        });
        const page = await ctx.newPage();
        await page.goto(base+endpoint);
        await page.getByText(report.summary.question,{exact:true}).first().waitFor();
        const before = calls.length;
        await page.evaluate(() => { window.print = () => {window.__printBody = document.querySelector("[data-saved-report].saved-guide-print")?.textContent;}; });
        await page.getByRole("button",{name:"안내문 인쇄"}).click();
        await page.waitForFunction(() => Boolean(window.__printBody));
        assert((await page.evaluate(() => window.__printBody)).includes(report.summary.question));
        assert.deepEqual(calls.slice(before),["GET "+endpoint]);
        assert(calls.every(c => c==="GET /session" || c==="GET /source-review/managed-documents/access" || c==="GET "+endpoint));
        results.push({file,printInvocations:1,savedReportReadsOnPrint:1,modelRequests:0});
      } finally { await ctx.close(); }
    }
  } finally { await browser.close(); }
  fs.writeFileSync(path.join(folder,"browser-print.json"),JSON.stringify(results,null,2),{flag:"wx"});
}
main().catch(error=>{console.error(error);process.exitCode=1;});
