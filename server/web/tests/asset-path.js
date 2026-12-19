// Asset versions are transport details. Compare logical paths when checking
// which frontend modules are loaded and when comparing performance reports.
export function logicalAssetPath(pathname) {
  return pathname.replace(/^\/_web-assets\/[0-9a-f]{64}(?=\/)/, '');
}
