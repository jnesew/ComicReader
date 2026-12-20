# PComics 1.9.0

- Large CBZ comics open faster and use less temporary storage when PComics
  can read them directly without copying the entire file.
- PComics starts loading your page before indexing the rest of the comic.
- During bulk imports and folder scans, the first comic appears immediately
  and the library adds the rest in batches.
- PComics stops reading an open CBZ if it detects that the file has changed.
