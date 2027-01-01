// Disposable, read-only UI probe. The isolated session cookie arrives on stdin and stays in memory.
const assert = require("node:assert/strict");
const http = require("node:http");
const fs = require("node:fs/promises");
const path = require("node:path");
const os = require("node:os");
const {spawn} = require("node:child_process");
const {createRequire} = require("node:module");
const delay = ms => new Promise(done => setTimeout(done, ms));
async function stage(value) {
    if (process.env.FH_TRIAL_PRINT_STATUS)
        await fs.appendFile(process.env.FH_TRIAL_PRINT_STATUS, value+"\n");
}

async function main() {
    const chunks = [];
    for await (const chunk of process.stdin) chunks.push(chunk);
    const {frontend, port, id, cookieName, token} = JSON.parse(Buffer.concat(chunks));
    assert(/^\d+$/.test(port) && Number(port) > 0 && Number(port) < 65536 && /^[a-f0-9-]{36}$/.test(id));
    const app = createRequire(path.join(frontend, "package.json"))("next")({dev:false, dir:frontend});
    await app.prepare();
    await stage("FRONTEND_READY");
    const handle = app.getRequestHandler();
    const reportPath = "/api/v1/guidance/reports/" + id;
    let reads = 0;
    const server = http.createServer(async (req,res) => {
        try {
            if (!req.url.startsWith("/api/v1/")) return await handle(req,res);
            if (req.method !== "GET" || ![reportPath,"/api/v1/session","/api/v1/source-review/managed-documents/access"].includes(req.url)) {
                res.writeHead(403).end();
                return;
            }
            const response = await fetch("http://127.0.0.1:"+port+req.url, {
                redirect:"error", headers:{cookie:req.headers.cookie || ""}, signal:AbortSignal.timeout(5000)
            });
            if (req.url === reportPath && response.ok) reads++;
            res.writeHead(response.status, {"Content-Type":"application/json", "Cache-Control":"no-store"});
            res.end(Buffer.from(await response.arrayBuffer()));
        } catch { res.writeHead(502).end(); }
    });
    await new Promise(resolve => server.listen(0,"127.0.0.1",resolve));
    const origin = "http://127.0.0.1:"+server.address().port;
    const tempRoot=await fs.realpath(os.tmpdir());
    const profile = await fs.mkdtemp(path.join(tempRoot,"fh-diagnostic-print-"));
    const browser = spawn("C:/Program Files/Google/Chrome/Application/chrome.exe", [
        "--headless=new","--remote-debugging-pipe","--disable-background-networking","--no-first-run","--no-proxy-server",
        "--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1","--user-data-dir="+profile
    ], {windowsHide:true, stdio:["ignore","ignore","ignore","pipe","pipe"]});
    const pending = new Map();
    let sequence=0, sessionId, buffer="";
    browser.stdio[4].setEncoding("utf8").on("data", data => {
        buffer+=data;
        let end;
        while ((end=buffer.indexOf("\0"))>=0) {
            const msg=JSON.parse(buffer.slice(0,end));
            buffer=buffer.slice(end+1);
            const callback=pending.get(msg.id);
            if (callback) {
                pending.delete(msg.id);
                clearTimeout(callback.timer);
                msg.error ? callback.reject(new Error("Browser command failed")) : callback.resolve(msg.result);
            }
        }
    });
    function send(method,params={}) {
        return new Promise((resolve,reject) => {
            const id=++sequence;
            const timer=setTimeout(()=>{
                pending.delete(id);
                reject(new Error("Browser command deadline"));
            },8000);
            pending.set(id,{resolve,reject,timer});
            browser.stdio[3].write(JSON.stringify({id,method,params,sessionId})+"\0");
        });
    }
    async function evaluate(expression) {
        const result=await send("Runtime.evaluate",{expression,returnByValue:true});
        assert(!result.exceptionDetails);
        return result.result.value;
    }
    async function waitFor(expression) {
        for (let i=0;i<120;i++) {
            if (await evaluate(expression)) return;
            await delay(150);
        }
        throw new Error("Print view deadline");
    }
    try {
        const {browserContextId}=await send("Target.createBrowserContext");
        const {targetId}=await send("Target.createTarget",{url:"about:blank",browserContextId});
        ({sessionId}=await send("Target.attachToTarget",{targetId,flatten:true}));
        await send("Network.enable");
        assert((await send("Network.setCookie",{name:cookieName,value:token,url:origin,httpOnly:true})).success);
        await send("Page.enable");
        await send("Page.navigate",{url:origin+"/guidance/reports/"+id});
        await stage("NAVIGATED");
        const button="[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='안내문 인쇄'&&!b.disabled)";
        await waitFor("!!("+button+")");
        await stage("BUTTON_READY");
        const before=reads;
        assert(before>0);
        // Capture the product's synchronous print layout before React restores the screen layout.
        await evaluate("window.print=()=>{const el=document.querySelector('[data-saved-report].saved-guide-print');"+
            "if(el && [...el.querySelectorAll('details')].every(d=>d.open)) window.trialPrintLayout=el.cloneNode(true)};"+
            button+".click();true");
        await waitFor("!!window.trialPrintLayout");
        await stage("LAYOUT_READY");
        assert.equal(reads,before+1);
        await evaluate("document.body.replaceChildren(window.trialPrintLayout); true");
        const pdf=await send("Page.printToPDF",{printBackground:true});
        assert(Buffer.from(pdf.data,"base64").subarray(0,5).toString()==="%PDF-");
        await stage("PDF_VERIFIED");
    } finally {
        if (browser.exitCode===null && browser.signalCode===null) {
            const exit=new Promise(resolve=>browser.once("close",resolve));
            browser.kill();
            await exit;
        }
        server.closeAllConnections();
        await new Promise(resolve=>server.close(resolve));
        await app.close();
        const resolved=await fs.realpath(profile);
        assert(resolved===profile && path.dirname(resolved)===tempRoot && path.basename(resolved).startsWith("fh-diagnostic-print-"));
        await fs.rm(resolved,{recursive:true,force:true,maxRetries:4});
    }
}
main().catch(()=>{process.exitCode=1;});
