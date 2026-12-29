---
summary: "CLI reference for `solomonprime completion` (generate/install shell completion scripts)"
read_when:
  - You want shell completions for zsh/bash/fish/PowerShell
  - You need to cache completion scripts under SolomonPrime state
title: "completion"
---

# `solomonprime completion`

Generate shell completion scripts and optionally install them into your shell profile.

## Usage

```bash
solomonprime completion
solomonprime completion --shell zsh
solomonprime completion --install
solomonprime completion --shell fish --install
solomonprime completion --write-state
solomonprime completion --shell bash --write-state
```

## Options

- `-s, --shell <shell>`: shell target (`zsh`, `bash`, `powershell`, `fish`; default: `zsh`)
- `-i, --install`: install completion by adding a source line to your shell profile
- `--write-state`: write completion script(s) to `$SOLOMONPRIME_STATE_DIR/completions` without printing to stdout
- `-y, --yes`: skip install confirmation prompts

## Notes

- `--install` writes a small "SolomonPrime Completion" block into your shell profile and points it at the cached script.
- Without `--install` or `--write-state`, the command prints the script to stdout.
- Completion generation eagerly loads command trees so nested subcommands are included.
