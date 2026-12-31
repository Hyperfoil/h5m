package io.hyperfoil.tools.h5m.pasted;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyArray;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * GraalVM ProxyArray backed by JqArray.
 * <p>
 * Supports all standard JavaScript array operations. On first mutation
 * ({@link #set} or {@link #remove}), the backing switches from the
 * immutable {@link JqArray} to a mutable {@link ArrayList} that supports
 * index-based set (including array growth), element removal with index
 * shifting, and nested proxy caching for mutation propagation.
 * <p>
 * {@link #getJqArray()} rebuilds an immutable JqArray from the current
 * mutable state, resolving any cached child proxies recursively.
 */
public class ProxyJqArray implements ProxyArray {

    private final JqArray original;
    // Mutable backing list, lazily created on first direct array mutation (set/remove).
    // Contains a mix of JqValue (for scalars/unaccessed elements) and
    // ProxyJqObject/ProxyJqArray (for cached child proxies).
    private List<Object> mutable;
    // Sparse cache of child proxies created on read while mutable == null,
    // avoiding a full ArrayList copy on read-only array access.
    private Map<Integer, Object> childProxies;
    private boolean mutated;

    public ProxyJqArray(JqArray node){
        this.original = node;
    }

    /**
     * Returns true if this array or any cached child proxy has been mutated.
     */
    boolean isDirty() {
        if (mutated) {
            return true;
        }
        if (childProxies != null) {
            for (Object val : childProxies.values()) {
                if (val instanceof ProxyJqObject pObj && pObj.isDirty()) {
                    return true;
                }
                if (val instanceof ProxyJqArray pArr && pArr.isDirty()) {
                    return true;
                }
            }
        }
        if (mutable != null) {
            for (Object val : mutable) {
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
     * Returns the current state as a JqArray, resolving any cached
     * child proxies and mutable-list changes. Returns the original JqArray
     * directly (preserving jjq tape backing) if neither this array nor any
     * cached child proxy was mutated.
     */
    public JqArray getJqArray() {
        if (!isDirty()) {
            return original;
        }
        if (mutable != null) {
            JqValue[] elements = new JqValue[mutable.size()];
            for (int i = 0; i < elements.length; i++) {
                elements[i] = ProxyJqObject.resolveOverlayValue(mutable.get(i));
            }
            return JqArray.ofTrusted(elements);
        }
        int len = original.length();
        JqValue[] elements = new JqValue[len];
        for (int i = 0; i < len; i++) {
            Object cached = childProxies != null ? childProxies.get(i) : null;
            elements[i] = cached != null ? ProxyJqObject.resolveOverlayValue(cached) : original.get(i);
        }
        return JqArray.ofTrusted(elements);
    }

    /**
     * Lazily initialize the mutable list by copying from the original
     * and preserving any already-cached child proxies.
     */
    private List<Object> ensureMutable() {
        if (mutable == null) {
            int len = original.length();
            mutable = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                Object cached = childProxies != null ? childProxies.get(i) : null;
                mutable.add(cached != null ? cached : original.get(i));
            }
            childProxies = null;
        }
        return mutable;
    }

    @Override
    public Object get(long index){
        int idx = (int) index;
        if (mutable != null) {
            if (idx < 0 || idx >= mutable.size()) {
                return null;
            }
            Object cached = mutable.get(idx);
            if (cached instanceof ProxyJqObject || cached instanceof ProxyJqArray) {
                return cached;
            }
            if (cached instanceof JqValue jqValue) {
                if (jqValue.isNull()) {
                    return null;
                }
                return wrapAndCache(idx, jqValue);
            }
            return cached;
        }

        if (idx < 0 || idx >= original.length()) {
            return null;
        }
        if (childProxies != null && childProxies.containsKey(idx)) {
            return childProxies.get(idx);
        }
        JqValue value = original.get(idx);
        if (value == null || value.isNull()) {
            return null;
        }
        return wrapAndCache(idx, value);
    }

    /**
     * Wrap a JqValue for GraalVM and cache it if it's a proxy type
     * (object/array) so nested mutations are visible.
     */
    private Object wrapAndCache(int index, JqValue value) {
        Object wrapped = Util.convertFromJq(value);
        if (wrapped instanceof ProxyJqObject || wrapped instanceof ProxyJqArray) {
            if (mutable != null) {
                mutable.set(index, wrapped);
            } else {
                if (childProxies == null) {
                    childProxies = new HashMap<>();
                }
                childProxies.put(index, wrapped);
            }
        }
        return wrapped;
    }

    @Override
    public void set(long index, Value value) {
        int idx = (int) index;
        List<Object> list = ensureMutable();
        mutated = true;
        JqValue jqValue = Util.convertToJqValue(value);
        Object toStore = jqValue != null ? jqValue : JqNull.NULL;
        // Support array growth: fill gaps with null if index is beyond current size
        while (idx >= list.size()) {
            list.add(JqNull.NULL);
        }
        list.set(idx, toStore);
    }

    @Override
    public boolean remove(long index){
        int idx = (int) index;
        List<Object> list = ensureMutable();
        if (idx < 0 || idx >= list.size()) {
            return false;
        }
        mutated = true;
        list.remove(idx);
        return true;
    }

    @Override
    public long getSize(){
        return mutable != null ? mutable.size() : original.length();
    }
}
