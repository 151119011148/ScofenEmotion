package com.emotion.config;

import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** V12 and V15–V18 came from a monolithic SQL script and expect its connection-local model ID. */
@Component
public class LegacyScoringMigrationCallback implements Callback {
    private static final Set<String> DEPENDENT = new HashSet<>(Arrays.asList("12", "15", "16", "17", "18"));

    @Override
    public boolean supports(Event event, Context context) {
        return event == Event.BEFORE_EACH_MIGRATE
                && context.getMigrationInfo() != null
                && context.getMigrationInfo().getVersion() != null
                && DEPENDENT.contains(context.getMigrationInfo().getVersion().getVersion());
    }

    @Override
    public boolean canHandleInTransaction(Event event, Context context) {
        return true;
    }

    @Override
    public void handle(Event event, Context context) {
        try (Statement statement = context.getConnection().createStatement()) {
            statement.execute("SET @fid = (SELECT id FROM t_scoring_model WHERE model_key='five_dim'), "
                    + "@fid2 = (SELECT id FROM t_scoring_model WHERE model_key='five_dim_v2')");
        } catch (SQLException e) {
            throw new FlywayException("Could not prepare the five_dim_v2 model ID for legacy migrations", e);
        }
    }
}
