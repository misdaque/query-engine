package com.nl2query.query_engine.retrieval;

import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaLink;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Scope;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RelationshipPathsTest {
    private SchemaLink edge(String a, String b) {
        return new SchemaLink(a, b, "ref", "key");
    }

    private Access graph(List<SchemaLink> links) {
        return new Access(null, Map.of(), links, Map.of());
    }

    @Test
    void zeroOptionalTablesSkipsIsolatedExpansionAndRetainsRequiredPaths() {
        var scope = mock(Scope.class);
        assertThat(RelationshipPaths.select(scope, Set.of("start"), Set.of(), List.of("start"), 0).tables())
                .containsExactly("start");
        verifyNoInteractions(scope);
        var linked = graph(List.of(edge("start","bridge"), edge("bridge","end"), edge("start","extra")));
        assertThat(RelationshipPaths.select(linked, Set.of("start"), Set.of("end"), List.of("extra"), 0).tables())
                .containsExactlyInAnyOrder("start", "bridge", "end");
    }

    @Test
    void selectsDistantBridgesInEitherDirectionAndStopsAtCycles() {
        var links = new ArrayList<SchemaLink>();
        for (int i=1; i<1200; i++) links.add(edge("n"+i, "n"+(i+1)));
        links.add(edge("n4", "n2"));
        var selection = RelationshipPaths.select(graph(links), Set.of("n1", "n8", "n12"), Set.of(),
                List.of("n12","n8","n1"), 2);
        assertThat(selection.required()).containsExactlyInAnyOrder("n1","n2","n4","n5","n6","n7","n8","n9","n10","n11","n12");
        assertThat(selection.tables()).containsAll(selection.required()).hasSizeLessThanOrEqualTo(13);
    }

    @Test
    void hubReservesNamedEntitiesAndChoosesRankedNeighborsWithTheirLinks() {
        var links = new ArrayList<SchemaLink>();
        for (int i=0; i<1500; i++) links.add(edge("node"+i, "center"));
        links.add(edge("node1460","leaf"));
        var selection = RelationshipPaths.select(graph(links),Set.of("center","node1460"), Set.of(),
                List.of("leaf","node800","unrelated"),2);
        assertThat(selection.tables()).containsExactlyInAnyOrder("center","node1460","leaf","node800");
        assertThat(selection.required()).containsExactlyInAnyOrder("center","node1460");
        var indirect = RelationshipPaths.select(graph(links), Set.of("center"), Set.of(),
                List.of("leaf", "unrelated"), 2);
        assertThat(indirect.tables()).containsExactlyInAnyOrder("center", "node1460", "leaf");
    }

    @Test
    void shortestPathIsStableAcrossCatalogOrderAndUsesRankingToBreakTies() {
        var links = new ArrayList<>(List.of(edge("a","x"),edge("b","x"),edge("a","y"),edge("y","b")));
        for (int i=0; i<2; i++) {
            var selection = RelationshipPaths.select(graph(links),Set.of("a","b"), Set.of(), List.of("a","b","y"), 1);
            assertThat(selection.required()).containsExactlyInAnyOrder("a","b","y");
            Collections.reverse(links);
        }
    }
}
