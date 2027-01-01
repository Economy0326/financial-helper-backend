"""Local one-case-at-a-time driver. Evidence directory inherits the restricted evaluation ACL."""
import hashlib, json, os, subprocess as sp, sys, zipfile
from pathlib import Path

if not __debug__:
    raise RuntimeError("Evaluation safeguards require normal Python mode")

v2=os.environ.get('FH_FINAL_VERSION')=='2'
mode=sys.argv[1]
db_name=('fh_final13_ai_v2_replay' if mode=='date-replay' else 'fh_final13_ai_v2') if v2 else 'fh_final13_ai'
work=Path('build/final-ai-13-v2' if v2 else 'build/final-ai-13').resolve()
raw=Path('var/stack-verify-local', 'final-13-paid-v2' if v2 else 'final-13-paid-v1').resolve()
src=Path('scripts/evaluation')
protocol=src/'final-13-evaluation.json'
frozen=json.loads(protocol.read_bytes())
cases=[q for q in frozen['cases'] if q['ai']]
assert [sum(q['ai']==group for q in cases) for group in ('direct','conditional','unsupported')]==[12,8,4]
def sha(p):
    with p.open('rb') as f: return hashlib.file_digest(f,'sha256').hexdigest()
def write(p,data):
    with p.open('x',encoding='utf8') as f: json.dump(data,f,ensure_ascii=False,indent=2)
def pg(sql):
    return sp.check_output(['docker','--context','desktop-linux','exec','-i','fh-cutover-check-db-1','psql','-XAtq','-v','ON_ERROR_STOP=1','-U','postgres','-d',db_name],input=('begin read only;'+sql+';rollback;').encode(),stderr=sp.PIPE).decode().strip()
jar=next(p for p in Path('build/libs').glob('*.jar') if 'plain' not in p.name)
run=work/'candidate'
cp=os.pathsep.join(map(str,[run/'BOOT-INF/classes',run/'BOOT-INF/lib/*',Path('build/classes/java/test').resolve(),run/'observer']))
receipt={'jarSha256':sha(jar),'questionsSha256':sha(protocol),'rubricSha256':sha(src/'local-final-evaluation.md'),'observerSha256':sha(src/'PublishedConsultationTrial.java'),'generation':frozen['generation']}
for path,digest in frozen['codeSha256'].items(): assert sha(Path(path))==digest,path
assert pg('select active_id from document_search_pointer where singleton')==frozen['generation']
assert pg('select count(distinct document_id),count(*) from eligible_document_search_chunk')=='13|44'
if v2:
    receipt.update(stoppingRulesSha256=sha(src/'final-13-ai-v2-protocol.md'),previousSpendNanoUsd=53843250,
                   guidanceTurnSha256=sha(Path('src/main/java/com/financialhelper/retrieval/GuidanceTurn.java')))
if mode=='freeze':
    assert not raw.exists() and pg('select count(*) from guidance_call_budget')=='0'
    raw.mkdir()
    with zipfile.ZipFile(jar) as z: z.extractall(run,members=[n for n in z.namelist() if n.startswith(('BOOT-INF/classes/','BOOT-INF/lib/'))])
    (run/'observer').mkdir()
    sp.run(['javac','-encoding','UTF-8','-cp',cp,'-d',str(run/'observer'),str(src/'PublishedConsultationTrial.java')],check=True)
    write(raw/'freeze.json',receipt)
    print(receipt)
    sys.exit()
assert mode in ('free','case','date-replay') and json.loads((raw/'freeze.json').read_bytes())==receipt
case=sys.argv[2]
index=next(i for i,c in enumerate(cases) if c['id']==case)
directory=(raw if mode=='case' else raw/('replay' if mode=='date-replay' else 'preflight'))/case
if mode=='case':
    for prev in cases[:index]:
        assert json.loads((raw/prev['id']/'review.json').read_bytes())['continue'] is True
    assert not list(raw.glob('*/STOP*')) and not (raw/'STOP.json').exists()
    assert pg('select count(*) from guidance_call_budget where sent_at is not null and cost_nano_usd is null')=='0'
    assert pg('select count(*) from guidance_reserved_call')=='0'
    assert raw.joinpath('preflight',cases[0]['id'],'preflight.json').is_file()
    assert 'BUILD SUCCESSFUL' in (work/'regression.log').read_text(encoding='utf8',errors='replace')
    assert 'VERIFIED Responses controller' in (work/'loopback.log').read_text(encoding='utf8',errors='replace')
    if v2:
        replay=raw/'replay'/'L13'
        assert json.loads((replay/'initial.json').read_bytes())['result']['body']['state']=='FAILED'
        assert (replay/'initial-recovery.json').is_file() and (replay/'2-create-reply.json').is_file()
        assert 'guidance_failure stage=REVIEW_REJECTED' in (replay/'product.log').read_text(encoding='utf8')
    assert os.environ.get('OPENAI_API_KEY')
directory.mkdir(parents=True,exist_ok=False)
cfg=dict(line.split('=',1) for line in Path('var/business-local/business.env').read_text().splitlines() if '=' in line)
env=os.environ.copy()
env.update(DB_URL='jdbc:postgresql://127.0.0.1:15485/'+db_name,DB_USERNAME=cfg['FH_DB_OWNER'].strip("'"),DB_PASSWORD=cfg['FH_DB_PASSWORD'].strip("'"),
    RAG_ENABLED='true',RAG_RESPONSES_ENDPOINT='https://api.openai.com/v1/responses',RAG_API_KEY=env.get('OPENAI_API_KEY','inert') if mode=='case' else 'inert',
    FH_FINAL_CASE=case,FINAL_TRIAL_DIR=str(directory),FINAL_TRIAL_MODE='live' if mode=='case' else ('date-replay' if mode=='date-replay' else 'offline'),
    KURE_RUNTIME_ENABLED='true',KURE_RUNTIME_ENDPOINT='http://127.0.0.1:18093',LAW_OPEN_API_ENABLED='false',KAKAO_LOGIN_ENABLED='false',NAVER_LOGIN_ENABLED='false')
with (directory/'product.log').open('xb') as f:
    proc=sp.run(['java','-cp',cp,'com.financialhelper.retrieval.PublishedConsultationTrial','--server.port=0','--server.address=127.0.0.1',
        '--app.rag.public-consultations-enabled=true','--app.managed-documents.check-cron=-','--app.managed-documents.startup-check-enabled=false',
        '--spring.flyway.enabled=false','--spring.jpa.hibernate.ddl-auto=validate'],env=env,stdout=f,stderr=sp.STDOUT)
print(case,mode,proc.returncode,sorted(p.name for p in directory.glob('*.json')))
if proc.returncode: print([s[:140] for s in (directory/'product.log').read_text(encoding='utf8',errors='replace').splitlines() if 'Exception in thread' in s or 'Caused by:' in s][-4:])
sys.exit(proc.returncode)
