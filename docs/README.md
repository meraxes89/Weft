# Engineering documentation

This directory is the authority for how Weft is built and why. Start at the
[subsystem index](SYSTEMS.md) — it lists all subsystems (`S01`–`S05`) with
their boundaries, source paths, and decisions.

## The contract

There are exactly four authoritative document types. A document's directory is
its type.

| Type | Question it answers | Location | Lifecycle |
|---|---|---|---|
| **System page** | What is this subsystem, what does it own? | [systems/](systems/) | Updated with code in the same PR |
| **ADR** | Why was this choice made, what was rejected? | [adr/](adr/) | Immutable; superseded by a new ADR |
| **RFC** | What is proposed, and what are the options? | [rfc/](rfc/) | Draft → In Review → Accepted / Rejected |
| **Playbook** | How do I build, test, or operate X? | [playbooks/](playbooks/) | Updated when the workflow changes |

Root `README.md` is navigational; subsystem truth lives in `systems/` and `adr/`.
Real-device experiment reports live in [WeftBenchmark/](WeftBenchmark/EXPERIMENT-001-v2336-ab-profiling.md).
Downstream consumer & KMP integration recipes live in [CONSUMER_INTEGRATION_GUIDE.md](playbooks/CONSUMER_INTEGRATION_GUIDE.md).

## Which document do I update?

| You changed… | Update… |
|---|---|
| Behaviour or boundary of a subsystem | its `Sxx` page in `docs/systems/`, same PR |
| Dependency, ABI, FFI boundary, or irreversible choice | **new ADR** in `docs/adr/`; never edit an accepted one |
| A proposal needing review before commitment | **new RFC** in `docs/rfc/`; if accepted, follow with an ADR |
| Build, test, or CI workflow | the relevant playbook + CI docs |
| User-facing shipped behaviour | append to `../CHANGELOG.md` |

## Integrity gate

`scripts/verify_docs.py` verifies:
1. Every markdown relative link resolves to an existing file.
2. Every subsystem in `docs/SYSTEMS.md` has a matching `docs/systems/Sxx-*.md` page.
3. Source paths referenced in `docs/SYSTEMS.md` exist in the repository.

Run it locally after doc edits:

```sh
python3 scripts/verify_docs.py
```
