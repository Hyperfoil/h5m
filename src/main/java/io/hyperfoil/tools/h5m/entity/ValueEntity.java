package io.hyperfoil.tools.h5m.entity;

import io.hyperfoil.tools.h5m.api.NodeType;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.persistence.*;
import jakarta.validation.constraints.NotNull;
import org.hibernate.annotations.Cache;
import org.hibernate.annotations.CacheConcurrencyStrategy;
import org.hibernate.annotations.Immutable;
import io.hyperfoil.tools.jjq.jakarta.JqValueColumn;
import org.hibernate.annotations.NativeGenerator;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

@Entity(name = "value")
@Table(indexes = {
    @Index(name = "idx_value_node_root", columnList = "node_id, root_id, id"),
    @Index(name = "idx_value_root_node", columnList = "root_id, node_id")
})
@Immutable
@Cacheable
@Cache(usage = CacheConcurrencyStrategy.READ_ONLY)
public class ValueEntity extends PanacheEntityBase {

    @Id
    @NativeGenerator
    public Long id;

    @Column(columnDefinition = "BYTEA")
    @JqValueColumn(lazy = true)
    @Basic(fetch = FetchType.LAZY)
    public JqValue data;

    //not yet used but the idea is to sort multiple values based on idx to preserve node output order for next nodes input
    public int idx;

    @ManyToOne(fetch = FetchType.LAZY   )
    @NotNull
    public NodeEntity node;

    @ManyToOne(fetch = FetchType.LAZY)
    public FolderEntity folder;

    /**
     * Denormalized upload root value ID for all derived values ({@code NULL} on root
     * values themselves and on orphan values with no {@link io.hyperfoil.tools.h5m.entity.node.RootNode}
     * ancestor). Allows root-scoped queries, chart alignment, ephemeral cleanup, and
     * root-grouped change detection to use direct indexed scans instead of recursive
     * {@code value_edge} CTEs.
     */
    @Column(name = "root_id")
    public Long rootId;

    @Column(updatable = false) // updatable = false ensures it's set only once
    private LocalDateTime createdAt;

    public LocalDateTime getCreatedAt() {return createdAt;}

    public Long getId(){return id;}

    //cannot cascade delete because this entity "owns" the reference to the parent values
    @ManyToMany(cascade = { CascadeType.PERSIST, CascadeType.MERGE }, fetch = FetchType.EAGER )
    @JoinTable(
            name="value_edge",
            joinColumns = @JoinColumn(name = "child_id"),
            inverseJoinColumns = @JoinColumn(name = "parent_id"),
            indexes = @Index(name = "idx_value_edge_parent", columnList = "parent_id, child_id", unique = true)
    )
    @OrderColumn(name = "idx")
    @Cache(usage = CacheConcurrencyStrategy.READ_ONLY)
    public List<ValueEntity> sources;

    public ValueEntity(){
        this.sources = new ArrayList<>();
    }
    public ValueEntity(FolderEntity folder, NodeEntity node){
        this();
        this.folder = folder;
        this.node = node;
    }
    public ValueEntity(FolderEntity folder, NodeEntity node, JqValue data){
        this();
        this.folder = folder;
        this.node = node;
        this.data = data;
    }
    public ValueEntity(FolderEntity folder, NodeEntity node, JqValue data, List<ValueEntity> sources){
        this.sources = new ArrayList<>(sources);
        this.folder = folder;
        this.node = node;
        this.data = data;
        deriveRootId();
    }

    @RegisterForReflection
    public record DataProjection(JqValue data) {} // field names must match with entity

    public String getPath(){
        String prefix = node.getId()+"="+idx;
        String suffix = (sources!=null ? ( ","+sources.stream().map(v->{
            return v.getPath();
        }).collect(Collectors.joining(","))) : "");
        return prefix+suffix;
    }

    @Override
    public void persist() {
        if (this.rootId == null && this.sources != null && !this.sources.isEmpty()) {
            // Ensure transient sources (relying on CascadeType.PERSIST) receive their IDs
            // before @PrePersist derives rootId for this entity.
            for (ValueEntity src : this.sources) {
                if (src != null && src.id == null) {
                    src.persist();
                }
            }
        }
        super.persist();
    }

    /**
     * Populates {@link #rootId} from {@link #sources} if not already set. Called eagerly
     * when sources are assigned (so {@code EntityManager.merge()} sees {@code rootId}
     * before merging the {@code @ManyToMany sources} collection) and again in {@link #prePersist()}.
     */
    public void deriveRootId() {
        if (this.rootId == null && this.sources != null && !this.sources.isEmpty()) {
            for (ValueEntity src : this.sources) {
                if (src == null) continue;
                if (src.rootId != null) {
                    this.rootId = src.rootId;
                    break;
                }
                if (src.id != null && src.node != null && src.node.type() == NodeType.ROOT) {
                    this.rootId = src.id;
                    break;
                }
            }
        }
    }

    @PrePersist
    public void prePersist() {
        if (this.createdAt == null) {
            this.createdAt = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        }
        deriveRootId();
    }

    public List<ValueEntity> getSources() {return this.sources;}

    @Override
    public String toString(){return "ValueEntity< id="+id+" node.id="+node.id+" idx="+idx+" >";}


    @Override
    public int hashCode(){
        return Objects.hash(id,node,/*sources,*/folder);
    }

    @Override
    public boolean equals(Object o){
        if(o instanceof ValueEntity v){
            if(this.id!=null && v.id!=null) {
                return Objects.equals(v.id, this.id);
            }
            if(Objects.equals(this.node, v.node) && Objects.equals(this.folder, v.folder)  && Objects.equals(this.sources, v.sources)){
                return true;
            }
        }
        return false;
    }

    public boolean dependsOn(ValueEntity source){
        if(source == null) return false;
        Queue<ValueEntity> queue = new ArrayDeque<>(sources);
        Set<Long> visited = new HashSet<>();
        boolean result = false;
        while(!queue.isEmpty() && !result){
            ValueEntity value = queue.poll();
            if (value.id != null && !visited.add(value.id)) {
                continue; // already visited — avoids redundant traversal of shared ancestors in diamond DAGs
            }
            result = value.equals(source);
            if(!result){
                queue.addAll(value.sources);
            }
        }
        return result;
    }
}
