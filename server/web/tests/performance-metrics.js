import { logicalAssetPath } from './asset-path.js';

// Resource Timing measures downloads in the actual browser, including cached
// resources. Keep capacity above the bundled module graph's default limit.
export async function configurePerformanceMeasurements(page) {
  await page.addInitScript(() => {
    performance.setResourceTimingBufferSize(4000);
    window.performanceMeasurementOverflow = false;
    performance.addEventListener('resourcetimingbufferfull', () => {
      window.performanceMeasurementOverflow = true;
    });
  });
}

export async function measureBrowserPhase(page, name, start = 0) {
  const measurement = await page.evaluate(async start => {
    // Give the ready UI a paint opportunity before taking the measurement.
    await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    const end = performance.now();
    const entries = [...performance.getEntriesByType('navigation'), ...performance.getEntriesByType('resource')];
    return {
      elapsedMs: Math.round(end - start),
      overflow: window.performanceMeasurementOverflow,
      resources: entries.flatMap(entry => {
        const url = new URL(entry.name);
        if (url.origin !== location.origin || !['http:', 'https:'].includes(url.protocol) ||
            entry.responseEnd <= start || entry.responseEnd > end) return [];
        return [{
          // Never retain query strings, headers or response contents.
          path: url.pathname,
          type: entry.initiatorType,
          startOffsetMs: Math.round(entry.startTime - start),
          durationMs: Math.round(entry.responseEnd - entry.startTime),
          timeToFirstByteMs: entry.requestStart > 0 && entry.responseStart >= entry.requestStart
            ? Math.round(entry.responseStart - entry.requestStart) : null,
          transferBytes: entry.transferSize,
          encodedBodyBytes: entry.encodedBodySize,
          decodedBodyBytes: entry.decodedBodySize,
        }];
      }),
    };
  }, start);

  if (measurement.overflow) throw new Error('Browser performance measurement buffer was exhausted');
  const groups = {
    api: { requests: 0, sessionRequests: 0, profileRequests: 0, transferBytes: 0, encodedBodyBytes: 0, decodedBodyBytes: 0, cachedResponses: 0 },
    assets: { requests: 0, transferBytes: 0, encodedBodyBytes: 0, decodedBodyBytes: 0, cachedResponses: 0 },
  };
  for (const resource of measurement.resources) {
    const logicalPath = logicalAssetPath(resource.path);
    if (logicalPath !== resource.path) resource.versionedAsset = true;
    resource.path = logicalPath;
    const group = resource.path.startsWith('/api/v1/') ? groups.api : groups.assets;
    group.requests++;
    if(resource.path==='/api/v1/auth/session')groups.api.sessionRequests++;
    if(resource.path==='/api/v1/me')groups.api.profileRequests++;
    group.transferBytes += resource.transferBytes;
    group.encodedBodyBytes += resource.encodedBodyBytes;
    group.decodedBodyBytes += resource.decodedBodyBytes;
    if (resource.transferBytes === 0 && resource.decodedBodyBytes > 0) group.cachedResponses++;
  }
  return {
    name, elapsedMs: measurement.elapsedMs,
    totalTransferBytes: groups.api.transferBytes + groups.assets.transferBytes,
    ...groups, resources: measurement.resources,
  };
}
