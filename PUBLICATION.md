# Release privacy review

Every release requires a fresh review before publishing a branch, tag, download, catalog entry or F-Droid submission. Use the publisher identity and the GitHub no-reply address. Check authors, committers, co-authors, taggers and project documentation. Use synthetic accounts and content for examples. Never include local paths, personal contacts, recovery records or credentials.

Run the publication check against the complete candidate history, the release tag and all packages. Run Gitleaks on history and the unpacked candidate. Review images, image metadata, permissions, network destinations, credentials, release copy and packaging recipes manually. Keep the private review record associated with the exact source and installer hashes. Any change requires a new review. Block publication on a failed or incomplete check. Verify live bytes and metadata after publication.

The automated check is an additional safeguard. It cannot establish that images, encrypted material or runtime traffic are safe on its own.
