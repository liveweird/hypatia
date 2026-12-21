import { useQuery, type UseQueryResult } from "@tanstack/react-query";
import { getSuggestedGraphLinks, type Graph, type SuggestedGraphLinks } from "../api/graph";

/**
 * The lines the waiting link suggestions make between the nodes of the graph on screen: a read of its own, asked only while the
 * switch is on and for the graph that is shown (not the one it is replacing). It never changes the graph, its nodes, its filters
 * or its layout. The key is under "graph", so what decides or changes a link or a suggestion refreshes it with the graph.
 */
export function useSuggestedGraphLinks(
  graph: { data: Graph | undefined; isPlaceholderData: boolean; isError: boolean },
  on: boolean,
): UseQueryResult<SuggestedGraphLinks> {
  const nodeIds = graph.data?.nodes.map((node) => node.id).sort((a, b) => a - b);
  const level = graph.data?.level;
  return useQuery({
    queryKey: ["graph", "suggestedLinks", level, nodeIds?.join(",")],
    queryFn: ({ signal }) => getSuggestedGraphLinks(level ?? "TABLE", nodeIds ?? [], signal),
    enabled: on && nodeIds !== undefined && nodeIds.length > 0 && !graph.isPlaceholderData && !graph.isError,
    // A quiet note and a button, not a second attempt behind the person's back.
    retry: false,
  });
}
