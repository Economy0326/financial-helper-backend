"""Attribute tokens in a saved, possibly unfinished Chat Completions JSON prefix locally."""
from collections import Counter
import argparse
import json
from pathlib import Path
import re

import tiktoken


def profile(folder, attempt):
    wire = json.loads((folder/f"request-{attempt}.json").read_bytes())
    receipt = next(r for r in map(json.loads,(folder/"responses.jsonl").read_bytes().splitlines())
                   if r["attempt"] == attempt)
    raw = (folder/f"completion-{attempt}.json").read_bytes()
    enc = tiktoken.encoding_for_model(wire["model"])
    # Mark only value payload bytes. Keys, punctuation, block kinds and delimiters are syntax.
    categories = {"quote":"quotation", "id":"citationId", "text":"answer", "missing":"missing",
                  "status":"status", "prompt":"clarification", "options":"clarification"}
    labels = ["syntax"] * len(raw)
    field = None
    for m in re.finditer(rb'"(?:\\.|[^"\\])*(?:"|$)', raw):
        if raw[m.end():].lstrip().startswith(b":"):
            field = json.loads(m.group())
        elif field in categories:
            start = m.start()+1
            end = m.end()-int(m.group().endswith(b'"'))
            labels[start:end] = [categories[field]]*(end-start)
    tokens = enc.encode(raw.decode("utf8"))
    counts = Counter()
    pos = 0
    for token in tokens:
        piece=enc.decode_single_token_bytes(token)
        assert raw[pos:pos+len(piece)] == piece
        counts[labels[pos]] += 1
        pos += len(piece)
    assert pos == len(raw)
    schema = json.dumps(wire["response_format"],ensure_ascii=False,separators=(",",":"))
    return dict(attempt=attempt,encoding=enc.name,bytes=len(raw),localOutputTokens=len(tokens),
                categories=counts,localInputResponseFormatTokens=len(enc.encode(schema)),usage=receipt["usage"],
                finish=receipt["finish"],milliseconds=receipt["latencyMs"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder",type=Path)
    parser.add_argument("attempt",type=int)
    args=parser.parse_args()
    print(json.dumps(profile(args.folder,args.attempt),ensure_ascii=False))
