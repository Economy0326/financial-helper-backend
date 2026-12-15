/* Replay measured public HTTP responses through the frozen search page in Chromium.
 * args: playwright driver directory, local frontend URL, run directory, question queue
 */
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const [driverDir, base, folder, queue] = process.argv.slice(2);
const rows = fs.readFileSync(path.join(folder, "natural-results.jsonl"), "utf8").trim().split("\n").map(JSON.parse);
const questions = new Map(JSON.parse(fs.readFileSync(queue, "utf8")).map(q => [q.id,q.question]));
const headers = {
  "Access-Control-Allow-Origin": base,
  "Access-Control-Allow-Credentials": "true",
  "Access-Control-Allow-Headers": "Content-Type,X-XSRF-TOKEN",
  "Access-Control-Allow-Methods": "GET,POST,OPTIONS",
  "Access-Control-Expose-Headers": "X-XSRF-TOKEN",
  "X-XSRF-TOKEN": "fixture",
  "Set-Cookie": "XSRF-TOKEN=fixture; Path=/; SameSite=Lax",
  "Cache-Control": "no-store",
};
(async () => {
  const browser = await require(driverDir).chromium.launch({
    executablePath: "C:/Program Files/Google/Chrome/Application/chrome.exe",
    args: ["--disable-background-networking", "--no-proxy-server", "--host-resolver-rules=EXCLUDE 127.0.0.1, MAP * ~NOTFOUND"],
  });
  const checked = [];
  try {
    for (const row of rows.filter(r => !r.pass && ["N04","N08","H01"].includes(r.id))) {
      const ctx = await browser.newContext();
      try {
        const calls = [];
        await ctx.route("**/api/v1/**", async route => {
          const req = route.request();
          const endpoint = new URL(req.url()).pathname.slice(7);
          if (req.method() === "OPTIONS") return route.fulfill({status:204,headers});
          calls.push(req.method()+" "+endpoint);
          let json;
          if (endpoint==="/session") json={authenticated:false};
          else if (endpoint==="/official-documents") json={documents:[],hasNext:false,page:0};
          else if (endpoint==="/official-documents/search" && req.method()==="POST") {
            assert.deepEqual(req.postDataJSON(),{question:questions.get(row.id)});
            json=row.hits;
          } else throw new Error("Unexpected route "+endpoint);
          return route.fulfill({status:200,headers,json});
        });
        const page = await ctx.newPage();
        await page.goto(base+"/official-search");
        await page.locator("#official-question").fill("  "+questions.get(row.id)+"  ");
        await page.locator("form[role=search] button").click();
        const cards = page.locator("main article");
        await cards.first().waitFor();
        assert.equal(await cards.count(),row.hits.length);
        let excerpts=0;
        for (const [n,hit] of row.hits.entries()) {
          const card = cards.nth(n);
          assert.equal(await card.locator("h2 a").getAttribute("href"),hit.document.url);
          assert((await card.locator("h2").innerText()).includes(hit.document.title));
          assert((await card.innerText()).includes(hit.document.organization));
          assert((await card.innerText()).includes(hit.document.published));
          if (hit.excerpts.length) {
            assert.equal(await card.locator("details").getAttribute("open"),null);
            await card.locator("summary").click();
            assert.deepEqual(await card.locator("blockquote").allTextContents(),hit.excerpts);
            excerpts+=hit.excerpts.length;
          }
        }
        assert.equal(calls.filter(c=>c.startsWith("POST ")).length,1);
        checked.push({id:row.id,arm:row.arm,cards:row.hits.length,excerpts,formPosts:1});
      } finally {await ctx.close();}
    }
    assert.equal(checked.length,6);
    fs.writeFileSync(path.join(folder,"natural-browser.json"),JSON.stringify(checked,null,2));
  } finally {await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
