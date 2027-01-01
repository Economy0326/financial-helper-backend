// Read-only print check using the reviewed isolated frontend. Credentials stay in memory.
const assert = require("node:assert/strict");
const path = require("node:path");
const {chromium} = require(path.resolve("build/stage1-freeze/driver/package"));

(async () => {
  const chunks=[];
  for await (const chunk of process.stdin) chunks.push(chunk);
  const {id,cookieName,token}=JSON.parse(Buffer.concat(chunks));
  assert(/^[a-f0-9-]{36}$/.test(id));
  const report="/api/v1/guidance/reports/"+id;
  const browser=await chromium.launch({channel:"chrome",args:["--disable-background-networking","--no-proxy-server"]});
  try {
    const page=await browser.newPage({serviceWorkers:"block"});
    let reads=0;
    await page.route("**/*",async route=>{
      const req=route.request(),url=new URL(req.url());
      if(req.method()!=="GET") return route.abort();
      if(url.origin==="http://localhost:3000") return route.continue();
      if(url.origin!=="http://localhost:8080" || ![report,"/api/v1/session","/api/v1/source-review/managed-documents/access"].includes(url.pathname)) return route.abort();
      const response=await fetch("http://127.0.0.1:18186"+url.pathname,{redirect:"error",headers:{cookie:cookieName+"="+token}});
      if(url.pathname===report && response.ok) reads++;
      return route.fulfill({status:response.status,body:Buffer.from(await response.arrayBuffer()),headers:{
        "content-type":"application/json","access-control-allow-origin":"http://localhost:3000","access-control-allow-credentials":"true"}});
    });
    await page.goto("http://localhost:3000/guidance/reports/"+id);
    const print=page.getByRole("button",{name:"안내문 인쇄"});
    await print.waitFor();
    assert(reads>0);
    const before=reads;
    await page.evaluate(()=>{window.print=()=>{
      const guide=document.querySelector("[data-saved-report].saved-guide-print");
      if(guide && [...guide.querySelectorAll("details")].every(d=>d.open)) window.printedGuide=guide.cloneNode(true);
    };});
    await print.click();
    await page.waitForFunction(()=>!!window.printedGuide);
    assert.equal(reads,before+1);
    await page.evaluate(()=>document.body.replaceChildren(window.printedGuide));
    assert.equal((await page.pdf()).subarray(0,5).toString(),"%PDF-");
  } finally {await browser.close();}
})().catch(()=>{console.error("Isolated saved report print check failed");process.exitCode=1;});
