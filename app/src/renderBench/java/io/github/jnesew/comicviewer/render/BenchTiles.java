package io.github.jnesew.comicviewer.render;

import org.json.JSONException;
import org.json.JSONObject;

/** Single-page raster workloads only. Each key is a zero-based page and a sample divisor. */
public final class BenchTiles {
    private BenchTiles() { }

    public static JSONObject inventory(RenderCoordinator shared, TileRenderer owner, boolean navigation) throws JSONException {
        synchronized (shared) {
            var optional = shared.snapshot(owner).keySet();
            JSONObject inventory = new JSONObject().put("visible", counts(shared.visibleTiles(owner, 0).snapshot().keySet()))
                    .put("optional", counts(optional));
            if (navigation) {
                org.json.JSONArray neighbor = new org.json.JSONArray();
                for (TileKey tile : optional) if (tile.page() == 1) {
                    neighbor.put(new org.json.JSONArray().put(tile.x()).put(tile.y()).put(tile.sample())
                            .put(tile.renderScale()).put(tile.width()).put(tile.height()));
                }
                inventory.put("neighbor_tiles", neighbor);
            }
            return inventory;
        }
    }

    private static JSONObject counts(Iterable<TileKey> keys) throws JSONException {
        JSONObject counts = new JSONObject();
        for (TileKey tile : keys) {
            String key = tile.page() + "/" + tile.sample();
            counts.put(key, counts.optInt(key) + 1);
        }
        return counts;
    }
}
