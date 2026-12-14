# Cloud Download Location

## Implemented in this stage

- Users can choose a folder through Android's Storage Access Framework from Settings > Cloud Download Location.
- The app stores the content URI and display label, and requests a persisted read/write grant. It does not store or infer a raw filesystem path.
- Users can change or clear the selected location. Clearing also releases the persisted URI permission when Android permits it.
- CloudDownloadExportService writes an explicitly supplied download stream directly into the chosen SAF folder; it does not create an intermediate plaintext file in app storage.
- Export filenames are sanitized and collision-safe. The service verifies the copied byte count and, when the document provider reports it, the resulting document size. An incomplete output is deleted on failure.
- A missing or revoked folder grant is reported rather than silently falling back to another directory.

## Not yet connected

This stage does not start cloud downloads and does not add a download button to remote files. The repository still lacks live Telegram/Drive/Dropbox/OneDrive download adapters and verified remote transfer APIs. The selected folder and safe export boundary are ready for those adapters to call once real authenticated download streams exist.

## Safety

- Cloud originals are never moved or deleted by a device download.
- No background download is started merely by selecting a folder.
- No plaintext original is cached in the app's private cache as part of this export path.
- If export fails or the destination grant is lost, the caller receives an error and the provider-side source remains untouched.