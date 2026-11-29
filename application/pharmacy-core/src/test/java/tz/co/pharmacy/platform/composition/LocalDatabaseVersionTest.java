package tz.co.pharmacy.platform.composition;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** QA-OPS-4: a local data directory of another PostgreSQL major is refused with what to do. */
class LocalDatabaseVersionTest {

  @Test
  @DisplayName("QA-OPS-4: another major's data directory is refused with guidance; ours is used")
  void dataDirectoryVersion(@TempDir Path directory) throws IOException {
    // A new directory (no PG_VERSION yet) is fine: the bundled server creates it.
    assertThatCode(() -> LocalDatabase.checkDataVersion(directory)).doesNotThrowAnyException();

    Files.writeString(directory.resolve("PG_VERSION"), "17\n");
    assertThatThrownBy(() -> LocalDatabase.checkDataVersion(directory))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("PostgreSQL 17")
        .hasMessageContaining("bundles PostgreSQL " + LocalDatabase.BUNDLED_MAJOR)
        .hasMessageContaining("pg_upgrade");

    Files.writeString(directory.resolve("PG_VERSION"), LocalDatabase.BUNDLED_MAJOR + "\n");
    assertThatCode(() -> LocalDatabase.checkDataVersion(directory)).doesNotThrowAnyException();
  }
}
