package io.hyperfoil.tools.h5m.pasted;

import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyArray;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * GraalVM ProxyObject backed by JqObject.
 * <p>
 * Supports all standard JavaScript object operations via copy-on-write:
 * {@link #putMember} and {@link #removeMember} store changes in an overlay
 * map, and child proxy objects/arrays are cached so that nested mutations
 * (e.g., {@code value["arr"][i].field = x}) are visible when the parent is
 * later accessed. {@link #getJqObject()} rebuilds the JqObject from the
 * overlay and cached children.
 */
public class ProxyJqObject implements ProxyObject {

    public static class InstanceCheck implements ProxyExecutable {

        @Override
        public Object execute(Value...args){
            if(args.length<1){
                return false;
            }else{
                Value obj = args[0];
                return obj.isProxyObject() && obj.asProxyObject() instanceof ProxyJqObject || obj.hasMembers();
            }
        }
    }

    private final JqObject original;
    // Direct mutations from putMember (JqValue, or wrapped ProxyJqObject/ProxyJqArray
    // when later read back via getMember). Lazy-initialized on first putMember.
    private Map<String, Object> overlay;
    // Read-only cache of child proxies created when reading original.get(key),
    // kept separate from overlay so untouched children stay on the base tape
    // without being passed to JqObject.withOverlay().
    private Map<String, Object> readProxies;
    // Keys removed via removeMember. Lazy-initialized.
    private Set<String> removed;
    // Tracks whether this object itself was mutated (putMember/removeMember).
    // Read-only child proxy caching alone does not dirty the object.
    private boolean mutated;

    public ProxyJqObject(JqObject node){
        this.original = node;
    }

    /**
     * Returns true if this proxy or any cached child proxy has been mutated.
     */
    boolean isDirty() {
        if (mutated) {
            return true;
        }
        if (readProxies != null) {
            for (Object val : readProxies.values()) {
                if (val instanceof ProxyJqObject pObj && pObj.isDirty()) {
                    return true;
                }
                if (val instanceof ProxyJqArray pArr && pArr.isDirty()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns the current state as a JqObject, merging any mutations
     * from the overlay (including nested proxy mutations) with the original.
     * Returns the original JqObject directly if neither this proxy nor any
     * cached child proxy was mutated. When mutated, delegates to
     * {@link JqObject#withOverlay} so tape-backed objects preserve their
     * underlying {@code JqDocument} tape without materializing or interning
     * untouched fields.
     */
    public JqObject getJqObject() {
        if (!isDirty()) {
            return original;
        }
        int maxUpdates = (overlay != null ? overlay.size() : 0)
                + (readProxies != null ? readProxies.size() : 0);
        String[] updKeys = maxUpdates > 0 ? new String[maxUpdates] : null;
        JqValue[] updVals = maxUpdates > 0 ? new JqValue[maxUpdates] : null;
        int updCount = 0;
        if (readProxies != null) {
            for (Map.Entry<String, Object> entry : readProxies.entrySet()) {
                Object val = entry.getValue();
                if (val instanceof ProxyJqObject pObj) {
                    if (pObj.isDirty()) {
                        updKeys[updCount] = JqValues.internFieldName(entry.getKey());
                        updVals[updCount] = pObj.getJqObject();
                        updCount++;
                    }
                } else if (val instanceof ProxyJqArray pArr) {
                    if (pArr.isDirty()) {
                        updKeys[updCount] = JqValues.internFieldName(entry.getKey());
                        updVals[updCount] = pArr.getJqArray();
                        updCount++;
                    }
                }
            }
        }
        if (overlay != null) {
            for (Map.Entry<String, Object> entry : overlay.entrySet()) {
                updKeys[updCount] = entry.getKey();
                updVals[updCount] = resolveOverlayValue(entry.getValue());
                updCount++;
            }
        }
        return original.withOverlay(updKeys, updVals, updCount, removed);
    }

    /**
     * Resolve an overlay value back to JqValue. If it's a cached child proxy,
     * recursively get its current state.
     */
    static JqValue resolveOverlayValue(Object value) {
        if (value instanceof ProxyJqObject proxyObj) {
            return proxyObj.getJqObject();
        } else if (value instanceof ProxyJqArray proxyArr) {
            return proxyArr.getJqArray();
        } else if (value instanceof JqValue jqValue) {
            return jqValue;
        } else {
            return JqNull.NULL;
        }
    }

    @Override
    public Object getMember(String key) {
        // Removed keys return null
        if (removed != null && removed.contains(key)) {
            return null;
        }
        // Check direct mutations first (putMember values and their wrapped proxies)
        if (overlay != null && overlay.containsKey(key)) {
            Object cached = overlay.get(key);
            if (cached instanceof ProxyJqObject || cached instanceof ProxyJqArray) {
                return cached;
            }
            // It's a JqValue from putMember — convert to proxy/primitive and keep in overlay
            if (cached instanceof JqValue jqValue) {
                Object wrapped = Util.convertFromJq(jqValue);
                if (wrapped instanceof ProxyJqObject || wrapped instanceof ProxyJqArray) {
                    overlay.put(key, wrapped);
                }
                return wrapped;
            }
            return cached;
        }
        // Check cached read-only child proxies from original
        if (readProxies != null) {
            Object cached = readProxies.get(key);
            if (cached != null) {
                return cached;
            }
        }

        JqValue value = original.get(key);
        if (value == null || value.isNull()) {
            return null;
        }
        Object wrapped = Util.convertFromJq(value);
        if (wrapped instanceof ProxyJqObject || wrapped instanceof ProxyJqArray) {
            if (readProxies == null) {
                readProxies = new HashMap<>();
            }
            readProxies.put(key, wrapped);
        }
        return wrapped;
    }

    @Override
    public Object getMemberKeys() {
        if (!mutated) {
            return ProxyArray.fromList(new ArrayList<>(original.keys()));
        }
        // Merge original keys with overlay keys, excluding removed keys
        int origSize = original.size();
        List<Object> keys = new ArrayList<>(origSize + (overlay != null ? overlay.size() : 0));
        Set<String> seen = overlay != null ? new HashSet<>((origSize + overlay.size()) * 2) : null;
        for (int i = 0; i < origSize; i++) {
            String key = original.keyAt(i);
            if (removed != null && removed.contains(key)) {
                continue;
            }
            keys.add(key);
            if (seen != null) {
                seen.add(key);
            }
        }
        if (overlay != null) {
            for (String key : overlay.keySet()) {
                if (seen.add(key)) {
                    keys.add(key);
                }
            }
        }
        return ProxyArray.fromList(keys);
    }

    @Override
    public boolean hasMember(String key) {
        if (removed != null && removed.contains(key)) {
            return false;
        }
        return (overlay != null && overlay.containsKey(key))
                || (readProxies != null && readProxies.containsKey(key))
                || original.has(key);
    }

    @Override
    public void putMember(String key, Value value) {
        if (overlay == null) {
            overlay = new LinkedHashMap<>();
        }
        String internedKey = JqValues.internFieldName(key);
        // If this key was previously removed, un-remove it
        if (removed != null) {
            removed.remove(internedKey);
        }
        // Keep readProxies strictly disjoint from overlay
        if (readProxies != null) {
            readProxies.remove(internedKey);
        }
        mutated = true;
        JqValue jqValue = Util.convertToJqValue(value);
        overlay.put(internedKey, jqValue != null ? jqValue : JqNull.NULL);
    }

    @Override
    public boolean removeMember(String key) {
        boolean existed = hasMember(key);
        if (existed) {
            if (removed == null) {
                removed = new HashSet<>();
            }
            removed.add(key);
            // Also remove from overlay and readProxies if present
            if (overlay != null) {
                overlay.remove(key);
            }
            if (readProxies != null) {
                readProxies.remove(key);
            }
            mutated = true;
        }
        return existed;
    }
}
