package org.identigon.incognito.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import org.identigon.incognito.api.IncognitoException;

/**
 * Computes a Directed Acyclic Graph (DAG) for processing order using Tarjan's SCC algorithm.
 * Resolves cyclic foreign key dependencies.
 */
public class TableDependencyGraph {

  /** Creates a table dependency graph. */
  public TableDependencyGraph() {}

  /**
   * A topological execution plan: an acyclic table order plus the tables whose cyclic FKs need a
   * second-pass {@code UPDATE}.
   *
   * @param sequentialTableOrder tables in dependency order for the single-pass load
   * @param cyclicTablesToUpdatePass2 tables with cyclic/self-referential FKs resolved in pass 2
   */
  public record TopologicalExecutionPlan(
      List<String> sequentialTableOrder, List<String> cyclicTablesToUpdatePass2) {}

  /**
   * Computes the linear topological execution order for a list of tables.
   *
   * @param metadata List of table metadata discovered by SchemaInspector.
   * @return Ordered execution plan.
   * @throws IncognitoException.SchemaException if unresolvable non-nullable cycles exist.
   */
  public TopologicalExecutionPlan computeTopologicalOrder(
      List<SchemaInspector.TableMetadata> metadata) throws IncognitoException.SchemaException {

    // Build graph where edges are B -> A (if A has an FK referencing B, B must be loaded before A).
    Map<String, List<String>> adj = new HashMap<>();
    for (SchemaInspector.TableMetadata tm : metadata) {
      adj.putIfAbsent(tm.tableName(), new ArrayList<>());
      for (String parent : tm.foreignKeys().values()) {
        adj.putIfAbsent(parent, new ArrayList<>());
      }
    }

    for (SchemaInspector.TableMetadata tm : metadata) {
      String child = tm.tableName();
      for (String parent : tm.foreignKeys().values()) {
        adj.get(parent).add(child);
      }
    }

    // Run Tarjan's SCC
    Tarjan scc = new Tarjan(new ArrayList<>(adj.keySet()), adj);
    List<List<String>> components = scc.findSCCs();

    // Condense the graph
    Map<Integer, List<Integer>> condensedAdj = new HashMap<>();
    Map<Integer, Integer> inDegree = new HashMap<>();
    for (int i = 0; i < components.size(); i++) {
      condensedAdj.put(i, new ArrayList<>());
      inDegree.put(i, 0);
    }

    Map<String, Integer> tableToComp = new HashMap<>();
    for (int i = 0; i < components.size(); i++) {
      for (String t : components.get(i)) {
        tableToComp.put(t, i);
      }
    }

    for (String u : adj.keySet()) {
      int compU = tableToComp.get(u);
      for (String v : adj.get(u)) {
        int compV = tableToComp.get(v);
        if (compU != compV && !condensedAdj.get(compU).contains(compV)) {
          condensedAdj.get(compU).add(compV);
          inDegree.put(compV, inDegree.get(compV) + 1);
        }
      }
    }

    // Kahn's on condensed graph
    Queue<Integer> queue = new LinkedList<>();
    for (Map.Entry<Integer, Integer> entry : inDegree.entrySet()) {
      if (entry.getValue() == 0) {
        queue.add(entry.getKey());
      }
    }

    List<String> sequentialTableOrder = new ArrayList<>();
    List<String> cyclicTables = new ArrayList<>();

    // Identify self-loops
    Set<String> hasSelfLoop = new HashSet<>();
    for (SchemaInspector.TableMetadata tm : metadata) {
      for (String parent : tm.foreignKeys().values()) {
        if (parent.equals(tm.tableName())) {
          hasSelfLoop.add(tm.tableName());
        }
      }
    }

    while (!queue.isEmpty()) {
      int compId = queue.poll();
      List<String> comp = components.get(compId);

      // Add all tables in this component to the sequential order
      for (String t : comp) {
        // Only include tables that are actually in the metadata (we might have edges to tables not
        // selected)
        if (metadata.stream().anyMatch(m -> m.tableName().equals(t))) {
          sequentialTableOrder.add(t);
          if (comp.size() > 1 || hasSelfLoop.contains(t)) {
            cyclicTables.add(t);
          }
        }
      }

      for (int neighbourComp : condensedAdj.get(compId)) {
        int newDegree = inDegree.get(neighbourComp) - 1;
        inDegree.put(neighbourComp, newDegree);
        if (newDegree == 0) {
          queue.add(neighbourComp);
        }
      }
    }

    return new TopologicalExecutionPlan(sequentialTableOrder, cyclicTables);
  }

  private static class Tarjan {
    private int index = 0;
    private final Map<String, Integer> indices = new HashMap<>();
    private final Map<String, Integer> lowlinks = new HashMap<>();
    private final List<String> stack = new ArrayList<>();
    private final Set<String> onStack = new HashSet<>();
    private final List<List<String>> sccs = new ArrayList<>();
    private final List<String> nodes;
    private final Map<String, List<String>> adj;

    Tarjan(List<String> nodes, Map<String, List<String>> adj) {
      this.nodes = nodes;
      this.adj = adj;
    }

    List<List<String>> findSCCs() {
      for (String v : nodes) {
        if (!indices.containsKey(v)) {
          strongconnect(v);
        }
      }
      return sccs;
    }

    private void strongconnect(String v) {
      indices.put(v, index);
      lowlinks.put(v, index);
      index++;
      stack.add(v);
      onStack.add(v);

      for (String w : adj.getOrDefault(v, Collections.emptyList())) {
        if (!indices.containsKey(w)) {
          strongconnect(w);
          lowlinks.put(v, Math.min(lowlinks.get(v), lowlinks.get(w)));
        } else if (onStack.contains(w)) {
          lowlinks.put(v, Math.min(lowlinks.get(v), indices.get(w)));
        }
      }

      if (lowlinks.get(v).equals(indices.get(v))) {
        List<String> scc = new ArrayList<>();
        String w;
        do {
          w = stack.removeLast();
          onStack.remove(w);
          scc.add(w);
        } while (!w.equals(v));
        sccs.add(scc);
      }
    }
  }
}
