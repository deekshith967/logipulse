/**
 * A lazily loaded page whose code could not be fetched: typically a tab opened before a new version was deployed (the
 * old file names no longer exist). Browsers word this differently; these are the common messages.
 */
export function isChunkLoadError(error: unknown): boolean {
  if (!(error instanceof Error)) {
    return false;
  }
  return error.name === 'ChunkLoadError'
    || /dynamically imported module|Importing a module script failed|error loading dynamically imported module|Unable to preload CSS/i.test(error.message);
}
