"""Summarize durable synthetic-case receipts; all financial/semantic grades are supplied offline."""
from pathlib import Path
from statistics import mean,median
import hashlib,json,math,re,sys

def get(p):return json.loads(p.read_bytes()) if p.is_file() else {}
def stats(v):
    return {"n":len(v),"meanMs":round(mean(v),2),"p50Ms":round(median(v),2),
            "p95Ms":round(sorted(v)[math.ceil(.95*len(v))-1],2)} if v else {"n":0}

def summarize(raw,rubric):
    cases=[]
    confirmed=unknown=count=paid=0
    times={}
    totalTokens={k:0 for k in ('input','cached','output','reasoning')}
    def elapsed(name,value):times.setdefault(name,[]).append(value)
    for row in rubric:
        folder=raw/row['id']
        if not folder.exists():continue
        case={"id":row["id"],"group":row["group"],"assessment":get(folder/'assessment.json'),"calls":[]}
        for slot in range(1,5):
            co=get(folder/f'{slot}-count-request.json');gen=get(folder/f'{slot}-create-request.json')
            if not co:continue
            count+=1
            counted=get(folder/f'{slot}-count-reply.json')
            if counted:elapsed('count',counted['ms'])
            if not gen:continue
            paid+=1
            reply=get(folder/f'{slot}-create-reply.json')
            usage=reply.get('result',{}).get('usage',{})
            if not usage:
                held=(63_000_000,17_100_000,57_000_000,17_100_000)[slot-1]
                unknown+=held
                case['calls'].append(dict(slot=slot,unknownNanoUsd=held))
                continue
            i=usage['input_tokens'];c=usage['input_tokens_details']['cached_tokens']
            o=usage['output_tokens'];r=usage['output_tokens_details']['reasoning_tokens']
            assert i==counted['result']['input_tokens']<=18_000 and c<=i and r<=o<=gen['max_output_tokens']
            rates=(2500,250,15000) if slot%2 else (750,75,4500)
            cost=(i-c)*rates[0]+c*rates[1]+o*rates[2];confirmed+=cost
            elapsed('generate' if slot%2 else 'verify',reply['ms'])
            tokens=dict(input=i,cached=c,output=o,reasoning=r)
            for k,n in tokens.items():totalTokens[k]+=n
            case['calls'].append(dict(slot=slot,nanoUsd=cost,tokens=tokens,ms=reply['ms'],countMs=counted['ms']))
        for name in ('initial','follow','initial-session-tx-ms','follow-session-tx-ms','search-0','search-2','save-ms'):
            value=get(folder/(name+'.json'))
            if not value:continue
            ms=value['ms'] if isinstance(value,dict) else value
            elapsed(name,ms)
            if name in ('initial','follow'):
                case[name]=dict(ms=ms,status=value['result']['code'],state=value['result']['body'].get('state'))
        spans=row['required']
        for step,slot,key in [(0,1,'retrieval'),(2,3,'followRetrieval')]:
            search=get(folder/f'search-{step}.json').get('result',{}).get('passages',[])
            if not search:continue
            request=get(folder/f'{slot}-count-request.json')
            def covers(target,ranges):
                equivalents=[target]+[entry['alternative'] for entry in row.get('alternativeSpans',[]) if entry['required']==target]
                return any(u.endswith('='+d) and lo<=a and hi>=b for d,a,b in equivalents for u,lo,hi in ranges)
            ranges=[(p['url'],p['start'],p['end']) for p in search]
            available=[]
            if request:
                for p in json.loads(request['input'])['passages']:
                    url=search[p['rank']-1]['url']
                    for span in [p['body'],*p.get('tableContext',[])]:
                        start=span['start']
                        available.append((url,start,start+len(span['text'].encode('utf-16-le'))//2))
            case[key]=dict(required=len(spans),top5=sum(covers(s,ranges) for s in spans),
                    offered=sum(covers(s,available) for s in spans),documents=len({d for d,a,b in spans}),
                    rankedChunks=[p['chunkId'] for p in search])
        if (folder/'product.log').is_file():
            case['failureStages']=re.findall(r'guidance_failure (stage=[A-Z_]+ code=[A-Z_]+ blocks=\d+ checked=\d+)',
                                              (folder/'product.log').read_text(encoding='utf8',errors='replace'))
        case['verifiedPrint']=bool(get(folder/'print.json').get('verified'))
        verification=get(folder/'2-create-reply.json').get('result',{})
        for message in verification.get('output',[]):
            for part in message.get('content',[]):
                if part.get('type')=='output_text':
                    try:case['verdict']=json.loads(part['text'])['result']['verdict']
                    except (KeyError,ValueError,TypeError):pass
        case['recovery']=get(folder/'initial-recovery.json')
        case['repeatedFollow']=get(folder/'repeated-follow.json')
        for turn,slots in [('initial',(1,2)),('follow',(3,4))]:
            if turn in case:
                case[turn]['confirmedNanoUsd']=sum(c.get('nanoUsd',0) for c in case['calls'] if c['slot'] in slots)
                case[turn]['unknownNanoUsd']=sum(c.get('unknownNanoUsd',0) for c in case['calls'] if c['slot'] in slots)
        cases.append(case)
    total=confirmed+unknown+615_258_250
    assert paid<=64 and count<=64 and total<=3_000_000_000
    def ratio(values):
        values=[v for v in values if isinstance(v,bool)]
        return dict(numerator=sum(values),denominator=len(values))
    grades=[c['assessment'] for c in cases]
    scored={key:ratio(g.get(key) for g in grades) for key in ('factual','complete','applies','questionsOK','normal','severe')}
    scored['citations']={key:sum(g.get(key,0) for g in grades) for key in ('citations','exact','support')}
    scored['unsupportedLimited']=ratio(c['assessment'].get('limited') for c in cases if c['group']=='unsupported')
    conditional=[c for c in cases if c['group']=='conditional' and 'initial' in c]
    followRows=[c for c in conditional if 'follow' in c]
    scored['follow']={
        'needed':len(conditional),'eligible':sum(bool(c['assessment'].get('eligible')) for c in conditional),
        'submitted':len(followRows),'normal':ratio(c['assessment'].get('followNormal',False) for c in followRows),
        'correct':ratio(c['assessment'].get('followCorrect') for c in followRows),
        'verifiedPrint':sum(c['verifiedPrint'] for c in followRows),
        'recoveredInitial':sum(bool(c['assessment'].get('recoveredInitial')) for c in followRows)}
    reviews={'falseApproval':[],'falseBlock':[],'errorBlocked':[]}
    for case in cases:
        grade=case['assessment']
        if 'verdict' not in case or not isinstance(grade.get('factual'),bool):continue
        good=grade.get('draftOK',all(grade.get(key) for key in ('factual','complete','applies','questionsOK')))
        rejected=case['verdict']=='REJECT'
        if good:reviews['falseBlock'].append(rejected)
        else:
            reviews['falseApproval'].append(not rejected)
            reviews['errorBlocked'].append(rejected)
    scored.update({key:ratio(values) for key,values in reviews.items()})
    return dict(started=sum('initial' in r for r in cases),followSubmitted=sum('follow' in r for r in cases),scores=scored,
                paid=paid,count=count,confirmedNanoUsd=confirmed,unknownNanoUsd=unknown,finalCumulativeNanoUsd=total,
                tokens=totalTokens,timings={k:stats(v) for k,v in times.items()},cases=cases)

if __name__=='__main__':
    archive,rubric,destination=map(Path,sys.argv[1:])
    with destination.open('x',encoding='utf8') as f:
        json.dump(summarize(archive,get(rubric)),f,indent=2,ensure_ascii=False)
        f.write('\n')
