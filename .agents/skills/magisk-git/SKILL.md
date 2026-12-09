---
name: magisk-git
description: Prepare KitsuneMagisk commits and pull requests and verify integration into the maintained branch.
---

# KitsuneMagisk Git conventions

Follow the maintainer’s request for staging, commits, pushes and merges. An explicit integration request covers its routine Git steps. Review the working tree and existing pull requests first so unrelated edits and unmerged work are preserved. Target `next-system` for maintained development.

Use a short imperative subject consistent with the nearby history. When a body is useful, leave a blank line and explain the reason, affected behavior and compatibility implications. Credit human contributors and preserve upstream authorship. Omit tool credits and generated-by or assistance trailers from commits, pull requests and repository text.

For an upstream import, identify the source revision and Kitsune-specific changes. Include the relevant verification in the pull request. Check the remote head and applicable CI before merging, then confirm the merged branch contains the reviewed change. [Contributing](../../../CONTRIBUTING.md)
