# AGENTS

Guidelines for AI assistants (and humans) making changes in this repository.

## Branch naming

Branch names must follow the format:

```
classifier/summary
```

Rules:

- The classifier must be one of `bugfix`, `feature`, or `refactor`.
- The summary is a two-word overview of what is going to be done in the branch, with the two words joined by a hyphen.

Example:

```
feature/mux-fallback
```

## Commit trailer for AI-assisted work

Every commit that an AI model assisted must carry a trailer naming the model and its quantization:

```
Model-assisted-by: <user>/<model>:<quant>
```

Example:

```
Make the no-JS mux fallback reachable by the video element

- The fallback source was nested inside <noscript>, which is not part of a media
  element's source list, so the browser never saw the stream.

Model-assisted-by: ISTA-DASLab/Qwen3.8-Flash-Next-GSQ-RCO-GGUF:Q2_0
```

Rules:

- The trailer is the last paragraph of the commit message, separated from the body by a blank line, so `git interpret-trailers --parse` can read it.
- Use the full Hugging Face-style reference (`user/model:quant`), not a short name or the serving provider.
- One trailer per commit; if several models contributed, list one line per model.
- Commits with no AI assistance need no trailer.
- When amending or rewriting history, keep the trailer on every affected commit.

## No inline comments

Do not add inline comments to code or templates; they add no value. Put any rationale or context in the commit message or pull request description instead.
