# Local browser QA

From the Backend repository root, start the local KURE runtime for browser QA:

```powershell
py -m retrieval_runtime.runtime --host 127.0.0.1 --port 8091
```

With PostgreSQL, the Backend and the Frontend running, check connectivity:

```powershell
.\scripts\local\check-qa-stack.ps1
```

For a fresh synthetic document-search and consultation test, use the isolated runner. It requires PostgreSQL tools on PATH and the cached KURE model in the runtime's Python environment.

```powershell
.\gradlew.bat --offline testClasses bootJar
python retrieval_runtime/tests/run_document_search.py --rag
```

The runner creates a temporary PostgreSQL cluster and search index. Before Flyway runs, it checks the data directory, database name, role and port. It uses synthetic documents and a loopback model. Run it again for a fresh fixture.

To check historical database constraints and upgrades, run the following with a local Docker Engine and the cached `postgres:16-alpine` image:

```powershell
.\scripts\local\run-synthetic-card-evidence-test.ps1 -HistoricalIntegrity
```

This mode checks document and chunk references, the generation pointer, and procedure constraints in private V76 schemas. Separate upgrade tests check Report ownership and evidence across V39→V40 and per-version search holds across V75→V76. Spring uses the current schema in a disposable PostgreSQL container with KURE and law API access disabled.
