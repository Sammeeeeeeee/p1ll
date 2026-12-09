# Working in this repo

- Start every change from the latest `main`. Open the pull request against `main`, never against another branch.
- If an earlier pull request is still open, ask whether to merge it first. Do not build on top of an unmerged branch.
- Release only from `main`. Merge first, then push tag `vX.Y.Z` on that `main` commit; the version comes from the tag. The Release workflow refuses a commit that is not on `main`.
