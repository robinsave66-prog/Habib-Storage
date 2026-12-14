# Cloud Recycle Bin Provider Contract

This change adds the safe provider boundary for a future Cloud Recycle Bin.

## Safety model

- Every operation is scoped to the selected stable `CloudAccount.id`; account display names are never used as identity.
- The account must exist and be connected before provider trash operations can run.
- A provider adapter must explicitly advertise each capability (list, move to trash, restore, permanent delete). An unsupported operation fails closed.
- Every returned trash item is checked against both the selected account ID and provider. Foreign-account results are rejected.
- Duplicate provider trash item IDs are rejected.
- The coordinator does not mutate the encrypted Vault catalogue, delete local encrypted originals, or remove another cloud replica.
- Permanent deletion is a separate explicit provider operation; moving to trash is not treated as permanent deletion.

## Current integration boundary

No live Telegram, Google Drive, Dropbox, or OneDrive trash adapter is included in this change. The current repository contains account metadata and encrypted credential storage, but does not yet contain authenticated provider file/trash APIs. Therefore this PR deliberately adds no Cloud Recycle Bin screen or pretend buttons. The UI must expose only operations backed by a real adapter and its advertised capabilities.

The contract is tested with fake adapters for account isolation, disconnected accounts, unsupported capabilities, malformed provider results, and operation routing. Those tests validate the boundary, not live provider behavior.
