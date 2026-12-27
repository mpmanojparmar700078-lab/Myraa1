# Myraa Local Memory

Myraa keeps conversation memory on the Android device in its Room database. This feature does not add Google Drive, cloud chat sync, or a remote conversation archive.

## Local chat archive

- Every saved user and assistant message remains in the Room `messages` table until the user clears chat history or app data is removed.
- `MessageDao.getMessagesPage(limit, offset)` reads the archive in stable newest-first pages.
- `MessageDao.searchMessages(query, limit, offset)` searches message text, normalized text, and topic labels.
- `MessageDao.getMessageCount()` reports the number of saved messages.
- `MemoryRepository` exposes bounded page/search methods and clamps page sizes to 1–200.
- `AssistantViewModel` exposes `chatHistoryResults`, `chatHistoryCount`, `loadChatHistoryPage()`, and `searchChatHistory()` for the UI.

The live reasoning context remains bounded to a recent window so long histories do not make each request excessively large. The full archive is independently available through paging and search.

## Privacy and lifecycle

User messages continue to pass through the existing privacy redaction before persistence. Archive search executes locally against Room. No network or cloud-sync code is introduced by this feature.

Uninstalling the app or clearing its storage can remove the local database. A clean install does not migrate an older installation's local chats.
