# Weft Agent Skills (`weft` Suite for `.claude` & `.gemini`)

Portable, zero-bloat Agent Skills for wiring `dev.weft:weft-*` (`0.3.0+`) into any Android or Compose Multiplatform repository with an accurate mental model and zero-allocation discipline.

## Included Skills

| Skill | Scope |
|---|---|
| [`weft`](weft/SKILL.md) | Core mental model, 2-plane architecture, Gradle/BOM setup, primitive router, and 7 pre-flight audit laws |
| [`weft-compose`](weft-compose/SKILL.md) | `WeftSlotChannel`, `Modifier.weftLayer`, `rememberWeftFrameHub`, `WeftBlurCache`, `AutoPark` + `WeftAtomicWakeChannel`, `Modifier.weftCanvasScope` |
| [`weft-playhead`](weft-playhead/SKILL.md) | `WeftPlayheadChannel`, 32-byte `WeftPlayheadLayout`, `WeftPlayheadConfig` presets (`Direct` / `Sweep` / `Steady`), `Modifier.weftPlayheadCanvas*` |
| [`weft-lyrics`](weft-lyrics/SKILL.md) | `WeftTimestampIndex`, `WeftDiscreteIntEffect`, `rememberWeftDiscreteInt`, `Modifier.weftTextSweep`, `WeftSweepSegments`, `WeftGlowPalette` |
| [`weft-shaders`](weft-shaders/SKILL.md) | `Modifier.weftShaderDraw` vs `Modifier.weftShaderEffect`, `WeftBitmapTexture` (`0xAABBGGRR` + `DATA_RAW`), and `WeftClaimGate` |

## Wire Into Any Repository

```bash
# Into a project's .claude/skills/ (Claude Code project scope)
mkdir -p /path/to/repo/.claude/skills
cp -r skills/weft* /path/to/repo/.claude/skills/

# Into a project's .agents/skills/ (Antigravity / Gemini project scope)
mkdir -p /path/to/repo/.agents/skills
cp -r skills/weft* /path/to/repo/.agents/skills/

# Or install globally for all repos on this machine:
mkdir -p ~/.claude/skills ~/.gemini/config/skills
cp -r skills/weft* ~/.claude/skills/
cp -r skills/weft* ~/.gemini/config/skills/
```
