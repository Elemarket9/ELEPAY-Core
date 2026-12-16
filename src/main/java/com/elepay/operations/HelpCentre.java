package com.elepay.operations;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.MomoNetworks;
import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import com.elepay.rails.RailTransactions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** Self-service: the public answers and live service status, and the console pages staff use to write the answers. */
@RestController
class HelpCentre {
    record PublicArticle(String audience, String question, String answer) {}

    /** {@code state}: working, disrupted (recent calls are failing) or unavailable. */
    record ServiceStatus(String kind, String network, String state) {}

    record Help(List<PublicArticle> articles, List<ServiceStatus> services) {}

    record HelpArticle(UUID id, String audience, String question, String answer, boolean published, String updatedBy,
                       OffsetDateTime updatedAt) {}

    record ArticleRequest(@NotBlank @Pattern(regexp = "payer|merchant|developer") String audience,
                          @NotBlank @Size(min = 5, max = 200) String question,
                          @NotBlank @Size(min = 5, max = 4000) String answer, boolean published) {}

    private final JdbcClient db;
    private final Audit audit;
    private final RailTransactions payments;
    private final List<String> networks;

    HelpCentre(JdbcClient db, Audit audit, RailTransactions payments, @Value(MomoNetworks.COLLECTION) String networks) {
        this.db = db;
        this.audit = audit;
        this.payments = payments;
        this.networks = List.copyOf(MomoNetworks.parse(networks));
    }

    @GetMapping("/v1/public/help")
    public Help publicHelp() {
        var articles = db.sql("SELECT audience, question, answer FROM help_article WHERE published ORDER BY audience, question")
                .query((rs, i) -> new PublicArticle(rs.getString(1), rs.getString(2), rs.getString(3))).list();
        List<ServiceStatus> services = new ArrayList<>();
        for (String network : networks) services.add(new ServiceStatus("momo", network, payments.serviceState("momo", network)));
        for (String kind : List.of("card", "ghqr")) {
            String state = payments.serviceState(kind, "card".equals(kind) ? "card" : null);
            if (!"not_set_up".equals(state)) services.add(new ServiceStatus(kind, null, state));
        }
        return new Help(articles, services);
    }

    @GetMapping("/v1/ops/help-articles")
    public List<HelpArticle> helpArticles() {
        Actor.current().requireOps();
        return db.sql("SELECT * FROM help_article ORDER BY audience, question").query(HelpCentre::map).list();
    }

    @PostMapping("/v1/ops/help-articles")
    @Transactional
    public HelpArticle addHelpArticle(@Valid @RequestBody ArticleRequest request) {
        return save(UUID.randomUUID(), request, """
                INSERT INTO help_article (id, audience, question, answer, published, updated_by)
                VALUES (:id, :audience, :question, :answer, :published, :by)""");
    }

    @PutMapping("/v1/ops/help-articles/{id}")
    @Transactional
    public HelpArticle changeHelpArticle(@PathVariable UUID id, @Valid @RequestBody ArticleRequest request) {
        return save(id, request, """
                UPDATE help_article SET audience = :audience, question = :question, answer = :answer,
                       published = :published, updated_by = :by, updated_at = now() WHERE id = :id""");
    }

    private HelpArticle save(UUID id, ArticleRequest r, String sql) {
        Actor actor = Actor.current();
        actor.require(Duty.EDIT_HELP);
        int changed = db.sql(sql).param("id", id).param("audience", r.audience()).param("question", r.question().trim())
                .param("answer", r.answer().trim()).param("published", r.published()).param("by", actor.subject()).update();
        if (changed == 0) throw ApiException.notFound("Article not found");
        audit.record(actor.subject(), "help_article.saved", "help_article:" + id,
                Map.of("question", r.question(), "published", r.published()));
        return db.sql("SELECT * FROM help_article WHERE id = :id").param("id", id).query(HelpCentre::map).single();
    }

    private static HelpArticle map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new HelpArticle(rs.getObject("id", UUID.class), rs.getString("audience"), rs.getString("question"),
                rs.getString("answer"), rs.getBoolean("published"), rs.getString("updated_by"),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
