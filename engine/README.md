
### Persistent transfer recovery (M1 checkpoint)

Interrupted incoming transfers now retain validated recovery metadata across application restarts. Recovery records expire after one hour and are stored in `transfer-resumes.json` inside the engine's data directory. The receiver reconstructs partial-file paths from validated relative paths rather than trusting absolute paths from disk. Both completed and partial files retain the SHA-256 identity checks introduced in the preceding M1 checkpoint.
