package com.odysseusinc.athena.repositories.athena;

import com.odysseusinc.athena.api.v1.controller.dto.DownloadHistoryDTO;
import com.odysseusinc.athena.exceptions.ValidationException;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.time.ZoneId;

@Repository
public class DownloadStatisticsRepository {
    public static final int PAGE_SIZE = 100;

    public record Filter(LocalDate from, LocalDate to, boolean licensedOnly, String keywords,
                         String sortBy, boolean sortAsc) {
        public Filter {
            if (from.isAfter(to)) {
                throw new ValidationException("From date must be on or before To date");
            }
        }
    }

    @FunctionalInterface
    public interface RowConsumer {
        void accept(DownloadHistoryDTO row) throws IOException;
    }

    // Collapse retries before expanding each bundle into vocabulary rows. The second DISTINCT
    // preserves the report's daily DTO equality even across different bundles and deleted users.
    private static final String REPORT = """
            WITH daily AS (
                SELECT DISTINCT bundle_id, user_id, CAST(download_time AT TIME ZONE :zone AS date) AS day_key
                FROM download_history
                WHERE download_time >= :start AND download_time < :end
            ), report AS (
                SELECT DISTINCT v.vocabulary_id_v5 COLLATE "C" AS code, d.day_key,
                       CASE WHEN u.id IS NOT NULL THEN coalesce(u.firstname, 'null') || ', ' ||
                            coalesce(u.lastname, 'null') END COLLATE "C" AS user_name,
                       u.email COLLATE "C" AS email, u.organization COLLATE "C" AS organization
                FROM daily d
                JOIN download_item i ON i.download_bundle_id = d.bundle_id
                JOIN vocabulary_conversion v ON v.vocabulary_id_v4 = i.vocabulary_id_v4
                LEFT JOIN users u ON u.id = d.user_id
                WHERE v.omop_req IS NULL
                  AND (NOT :licensedOnly OR v.available ~ '[^[:space:]]')
            )
            SELECT code, day_key, user_name, email, organization FROM report WHERE true
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate read;

    public DownloadStatisticsRepository(@Qualifier("dataSourceAthenaDB") DataSource source) {
        var template = new JdbcTemplate(source);
        // pgJDBC requires both a positive fetch size and a transaction to use a cursor.
        template.setFetchSize(500);
        jdbc = new NamedParameterJdbcTemplate(template);
        read = new TransactionTemplate(new JdbcTransactionManager(source));
        read.setReadOnly(true);
    }

    public void forEach(Filter filter, Integer page, RowConsumer consumer) throws IOException {
        var zone = ZoneId.systemDefault();
        var params = new MapSqlParameterSource()
                .addValue("zone", zone.getId())
                .addValue("start", filter.from().atStartOfDay(zone).toOffsetDateTime())
                .addValue("end", filter.to().plusDays(1).atStartOfDay(zone).toOffsetDateTime())
                .addValue("licensedOnly", filter.licensedOnly());
        StringBuilder sql = new StringBuilder(REPORT);
        String[] words = StringUtils.split(filter.keywords());
        for (int i = 0; i < words.length; i++) {
            // Search literal substrings, including % and _, with AND semantics.
            sql.append(" AND strpos(lower(concat_ws(' ', code, day_key, user_name, email, organization) COLLATE \"default\"), lower(:word")
                    .append(i).append(")) > 0");
            params.addValue("word" + i, words[i]);
        }
        String sortColumn = switch (filter.sortBy()) {
            case "date" -> "day_key";
            case "userName" -> "user_name";
            case "email" -> "email";
            case "organization" -> "organization";
            default -> "code";
        };
        sql.append(" ORDER BY ").append(sortColumn).append(filter.sortAsc() ? " ASC" : " DESC")
                .append(", code, day_key, user_name, email, organization");
        if (page != null) {
            if (page < 1) {
                throw new ValidationException("Page must be at least 1");
            }
            sql.append(" LIMIT :limit OFFSET :offset");
            params.addValue("limit", PAGE_SIZE + 1).addValue("offset", (page - 1L) * PAGE_SIZE);
        }
        try {
            read.executeWithoutResult(status -> jdbc.query(sql.toString(), params, (RowCallbackHandler) rs -> {
                DownloadHistoryDTO row = new DownloadHistoryDTO();
                row.setCode(rs.getString("code"));
                row.setDate(rs.getObject("day_key", LocalDate.class).atStartOfDay());
                row.setUserName(rs.getString("user_name"));
                row.setEmail(rs.getString("email"));
                row.setOrganization(rs.getString("organization"));
                try {
                    consumer.accept(row);
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            }));
        } catch (UncheckedIOException ex) {
            throw ex.getCause();
        }
    }
}
