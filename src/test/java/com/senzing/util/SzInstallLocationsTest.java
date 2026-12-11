package com.senzing.util;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import uk.org.webcompere.systemstubs.environment.EnvironmentVariables;
import uk.org.webcompere.systemstubs.stream.SystemErr;
import java.io.File;
import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests for {@link SzInstallLocations}.
 *
 * <p>Each test asserts the documented contract from
 * {@link SzInstallLocations}'s javadoc: the static
 * {@link SzInstallLocations#findLocations()} method discovers the
 * install via system properties, falls back to subdirectories of the
 * {@code senzing.path} root for support/resource/config, and throws
 * {@link IllegalStateException} when any required directory is
 * missing or invalid.
 *
 * <p>Uses a {@link FakeSenzingInstall} fixture built once per class
 * to provide a hermetic install tree on disk. Tests mutate process-wide system
 * properties, hence
 * {@link Execution.SAME_THREAD execution mode} and an
 * {@link AfterEach} hook that restores the senzing.* properties to
 * their pre-test values.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock(Resources.SYSTEM_ERR)
public class SzInstallLocationsTest
{
    private static final String[] PROPERTIES = {
        "senzing.path", "senzing.config.dir", "senzing.support.dir",
        "senzing.resource.dir"
    };

    private FakeSenzingInstall install;

    // -------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------

    @BeforeAll
    public void setUpFakeInstall()
        throws IOException
    {
        this.install = FakeSenzingInstall.build();
    }

    @AfterAll
    public void tearDownFakeInstall()
        throws IOException
    {
        if (this.install != null) {
            this.install.close();
        }
    }

    /**
     * Restore system-property state after every test. We always clear the
     * senzing.* properties; tests opt-in by setting whatever they need.
     */
    @AfterEach
    public void clearProperties()
    {
        for (String key : PROPERTIES) {
            System.clearProperty(key);
        }
    }

    // -------------------------------------------------------------------
    // Happy path
    // -------------------------------------------------------------------

    /**
     * With only {@code senzing.path} set to the fake install root,
     * {@link SzInstallLocations#findLocations()} must derive all five
     * documented locations:
     * {@code installDirectory = <root>/er},
     * {@code configDirectory = <root>/er/etc},
     * {@code supportDirectory = <root>/data},
     * {@code resourceDirectory = <root>/er/resources}, and
     * {@code templatesDirectory = <root>/er/resources/templates}.
     */
    @Test
    public void findLocationsHappyPathFromSenzingPath()
        throws Exception
    {
        System.setProperty("senzing.path", install.root().toString());

        SzInstallLocations result = SzInstallLocations.findLocations();
        assertNotNull(result);
        assertEquals(install.installDir().toFile().getCanonicalFile(),
                     result.getInstallDirectory().getCanonicalFile());
        assertEquals(install.configDir().toFile().getCanonicalFile(),
                     result.getConfigDirectory().getCanonicalFile());
        assertEquals(install.supportDir().toFile().getCanonicalFile(),
                     result.getSupportDirectory().getCanonicalFile());
        assertEquals(install.resourceDir().toFile().getCanonicalFile(),
                     result.getResourceDirectory().getCanonicalFile());
        assertEquals(
            install.resourceDir()
                   .resolve("templates")
                   .toFile()
                   .getCanonicalFile(),
            result.getTemplatesDirectory().getCanonicalFile());
    }

    // -------------------------------------------------------------------
    // Explicit overrides take precedence over derivation from senzing.path
    // -------------------------------------------------------------------

    /**
     * An explicit {@code senzing.support.dir} system property must override the
     * {@code <senzing.path>/data} default.
     */
    @Test
    public void explicitSupportDirOverridesDefault()
        throws Exception
    {
        Path altSupport = Files.createTempDirectory("alt-support-");
        try {
            System.setProperty("senzing.path", install.root().toString());
            System.setProperty("senzing.support.dir", altSupport.toString());

            SzInstallLocations result = SzInstallLocations.findLocations();
            assertEquals(
                altSupport.toFile().getCanonicalFile(),
                result.getSupportDirectory().getCanonicalFile(),
                "Explicit senzing.support.dir must override the"
                + " default <senzing.path>/data");
        } finally {
            deleteRecursively(altSupport);
        }
    }

    /**
     * An explicit {@code senzing.resource.dir} system property must override
     * the {@code <install>/resources} default.
     */
    @Test
    public void explicitResourceDirOverridesDefault()
        throws Exception
    {
        Path altResource = Files.createTempDirectory("alt-resource-");
        try {
            System.setProperty("senzing.path", install.root().toString());
            System.setProperty("senzing.resource.dir", altResource.toString());

            SzInstallLocations result = SzInstallLocations.findLocations();
            assertEquals(
                altResource.toFile().getCanonicalFile(),
                result.getResourceDirectory().getCanonicalFile(),
                "Explicit senzing.resource.dir must override the"
                + " default <install>/resources");
        } finally {
            deleteRecursively(altResource);
        }
    }

    /**
     * An explicit {@code senzing.config.dir} system property must override the
     * default. The override directory must contain the required config files.
     */
    @Test
    public void explicitConfigDirOverridesDefault()
        throws Exception
    {
        Path altConfig = Files.createTempDirectory("alt-config-");
        writeRequiredConfigFiles(altConfig);
        try {
            System.setProperty("senzing.path", install.root().toString());
            System.setProperty("senzing.config.dir", altConfig.toString());

            SzInstallLocations result = SzInstallLocations.findLocations();
            assertEquals(
                altConfig.toFile().getCanonicalFile(),
                result.getConfigDirectory().getCanonicalFile(),
                "Explicit senzing.config.dir must override the" + " default");
        } finally {
            deleteRecursively(altConfig);
        }
    }

    // -------------------------------------------------------------------
    // Failure paths — IllegalStateException with a descriptive message
    // -------------------------------------------------------------------

    /**
     * If the {@code senzing.path} root has no {@code er/} install subdirectory,
     * {@link SzInstallLocations#findLocations()} must throw {@link
     * IllegalStateException} mentioning the install directory.
     *
     * <p>{@code findLocations()} prints the stack trace to
     * {@link System#err} before rethrowing, so the assertion runs
     * inside a {@link SystemErr} stub to keep the build log clean.
     */
    @Test
    public void findLocationsThrowsWhenInstallDirIsMissing()
        throws Exception
    {
        Path emptyRoot = Files.createTempDirectory("senzing-empty-");
        try {
            System.setProperty("senzing.path", emptyRoot.toString());

            new SystemErr().execute(() -> {
                IllegalStateException ise = assertThrows(
                    IllegalStateException.class,
                    SzInstallLocations::findLocations);
                assertTrue(
                    ise.getMessage().contains("installation directory")
                    || ise.getMessage()
                          .contains(emptyRoot.resolve("er").toString()),
                    "Expected message to mention the missing install"
                    + " directory: " + ise.getMessage());
            });
        } finally {
            deleteRecursively(emptyRoot);
        }
    }

    /**
     * If {@code senzing.support.dir} points at a non-existent directory,
     * {@link SzInstallLocations#findLocations()} must throw
     * {@link IllegalStateException} that names the support directory.
     * Stderr is captured because {@code findLocations()} prints the stack trace
     * before rethrowing.
     */
    @Test
    public void findLocationsThrowsWhenSupportDirIsMissing()
        throws Exception
    {
        Path nowhere = install.root().resolve("nonexistent-support");
        System.setProperty("senzing.path", install.root().toString());
        System.setProperty("senzing.support.dir", nowhere.toString());

        new SystemErr().execute(() -> {
            IllegalStateException ise = assertThrows(
                IllegalStateException.class, SzInstallLocations::findLocations);
            assertTrue(
                ise.getMessage().contains("support directory"),
                "Expected message to mention support directory: "
                + ise.getMessage());
        });
    }

    /**
     * If {@code senzing.resource.dir} points at a non-existent directory,
     * {@link SzInstallLocations#findLocations()} must throw {@link
     * IllegalStateException} that names the resource directory. Stderr is
     * captured because {@code findLocations()} prints the stack trace before
     * rethrowing.
     */
    @Test
    public void findLocationsThrowsWhenResourceDirIsMissing()
        throws Exception
    {
        Path nowhere = install.root().resolve("nonexistent-resource");
        System.setProperty("senzing.path", install.root().toString());
        System.setProperty("senzing.resource.dir", nowhere.toString());

        new SystemErr().execute(() -> {
            IllegalStateException ise = assertThrows(
                IllegalStateException.class, SzInstallLocations::findLocations);
            assertTrue(
                ise.getMessage().contains("resource directory"),
                "Expected message to mention resource directory: "
                + ise.getMessage());
        });
    }

    /**
     * If {@code senzing.config.dir} points at a non-existent directory,
     * {@link SzInstallLocations#findLocations()} must throw
     * {@link IllegalStateException} mentioning the config directory.
     * Stderr is captured because {@code findLocations()} prints the stack trace
     * before rethrowing.
     */
    @Test
    public void findLocationsThrowsWhenConfigDirIsMissing()
        throws Exception
    {
        Path nowhere = install.root().resolve("nonexistent-config");
        System.setProperty("senzing.path", install.root().toString());
        System.setProperty("senzing.config.dir", nowhere.toString());

        new SystemErr().execute(() -> {
            IllegalStateException ise = assertThrows(
                IllegalStateException.class, SzInstallLocations::findLocations);
            assertTrue(
                ise.getMessage().contains("config directory"),
                "Expected message to mention config directory: "
                + ise.getMessage());
        });
    }

    // -------------------------------------------------------------------
    // Accessors and toString
    // -------------------------------------------------------------------

    /**
     * {@link SzInstallLocations#toString()} must include each of the
     * five discovered locations and the development-build flag, per the format
     * produced by the implementation.
     */
    @Test
    public void toStringIncludesAllPaths()
        throws Exception
    {
        System.setProperty("senzing.path", install.root().toString());
        SzInstallLocations result = SzInstallLocations.findLocations();
        String s = result.toString();
        assertTrue(s.contains("installDirectory"),
                   "toString must include installDirectory: " + s);
        assertTrue(s.contains("configDirectory"));
        assertTrue(s.contains("supportDirectory"));
        assertTrue(s.contains("resourceDirectory"));
        assertTrue(s.contains("templatesDirectory"));
        assertTrue(s.contains("developmentBuild"));
    }

    /**
     * For a regular install (install dir named {@code er}),
     * {@link SzInstallLocations#isDevelopmentBuild()} must return
     * false. The {@code dist}-named install dir is what flips this to true; our
     * fixture uses {@code er}.
     */
    @Test
    public void isDevelopmentBuildIsFalseForNormalInstall()
        throws Exception
    {
        System.setProperty("senzing.path", install.root().toString());
        SzInstallLocations result = SzInstallLocations.findLocations();
        assertFalse(
            result.isDevelopmentBuild(),
            "isDevelopmentBuild() must be false for er/-style" + " install");
    }

    // -------------------------------------------------------------------
    // Environment-variable equivalents
    // -------------------------------------------------------------------

    /**
     * If {@code senzing.path} is unset but {@code SENZING_PATH} is set in the
     * environment, {@code findLocations()} must use the env var to locate the
     * install.
     */
    @Test
    public void findLocationsFromSenzingPathEnvVar()
        throws Exception
    {
        new EnvironmentVariables("SENZING_PATH",
                                 install.root().toString()).execute(() -> {
            SzInstallLocations result = SzInstallLocations.findLocations();
            assertNotNull(result);
            assertEquals(install.installDir().toFile().getCanonicalFile(),
                         result.getInstallDirectory().getCanonicalFile());
        });
    }

    /**
     * If the {@code senzing.path} system property is empty / blank, the
     * implementation must fall back to {@code SENZING_PATH} per the
     * {@code length() == 0} guard.
     */
    @Test
    public void emptySenzingPathSystemPropertyFallsBackToEnvVar()
        throws Exception
    {
        System.setProperty("senzing.path", "   ");
        new EnvironmentVariables("SENZING_PATH",
                                 install.root().toString()).execute(() -> {
            SzInstallLocations result = SzInstallLocations.findLocations();
            assertNotNull(result,
                          "Empty senzing.path must fall back to SENZING_PATH");
        });
    }

    /**
     * {@code SENZING_SUPPORT_DIR} env var must be honored when
     * {@code senzing.support.dir} is unset.
     */
    @Test
    public void findLocationsFromSupportDirEnvVar()
        throws Exception
    {
        Path altSupport = Files.createTempDirectory("alt-support-env-");
        try {
            System.setProperty("senzing.path", install.root().toString());
            new EnvironmentVariables("SENZING_SUPPORT_DIR",
                                     altSupport.toString()).execute(() -> {
                SzInstallLocations result = SzInstallLocations.findLocations();
                assertEquals(altSupport.toFile().getCanonicalFile(),
                             result.getSupportDirectory().getCanonicalFile());
            });
        } finally {
            deleteRecursively(altSupport);
        }
    }

    /**
     * {@code SENZING_RESOURCE_DIR} env var must be honored when
     * {@code senzing.resource.dir} is unset.
     */
    @Test
    public void findLocationsFromResourceDirEnvVar()
        throws Exception
    {
        Path altResource = Files.createTempDirectory("alt-resource-env-");
        try {
            System.setProperty("senzing.path", install.root().toString());
            new EnvironmentVariables("SENZING_RESOURCE_DIR",
                                     altResource.toString()).execute(() -> {
                SzInstallLocations result = SzInstallLocations.findLocations();
                assertEquals(altResource.toFile().getCanonicalFile(),
                             result.getResourceDirectory().getCanonicalFile());
            });
        } finally {
            deleteRecursively(altResource);
        }
    }

    /**
     * {@code SENZING_CONFIG_DIR} env var must be honored when
     * {@code senzing.config.dir} is unset. The directory must contain the
     * required config files.
     */
    @Test
    public void findLocationsFromConfigDirEnvVar()
        throws Exception
    {
        Path altConfig = Files.createTempDirectory("alt-config-env-");
        writeRequiredConfigFiles(altConfig);
        try {
            System.setProperty("senzing.path", install.root().toString());
            new EnvironmentVariables("SENZING_CONFIG_DIR",
                                     altConfig.toString()).execute(() -> {
                SzInstallLocations result = SzInstallLocations.findLocations();
                assertEquals(altConfig.toFile().getCanonicalFile(),
                             result.getConfigDirectory().getCanonicalFile());
            });
        } finally {
            deleteRecursively(altConfig);
        }
    }

    /**
     * Empty {@code senzing.support.dir} is normalized to null, so the
     * implementation falls back to {@code <senzing.path>/data} per
     * {@link FakeSenzingInstall#supportDir()}.
     */
    @Test
    public void emptySupportDirSystemPropertyFallsBackToDefault()
        throws Exception
    {
        System.setProperty("senzing.path", install.root().toString());
        System.setProperty("senzing.support.dir", "");

        SzInstallLocations result = SzInstallLocations.findLocations();
        assertEquals(
            install.supportDir().toFile().getCanonicalFile(),
            result.getSupportDirectory().getCanonicalFile(),
            "Empty senzing.support.dir must fall back to the"
            + " <senzing.path>/data default");
    }

    /**
     * Empty {@code senzing.resource.dir} is normalized to null, so the
     * implementation falls back to {@code <install>/resources}.
     */
    @Test
    public void emptyResourceDirSystemPropertyFallsBackToDefault()
        throws Exception
    {
        System.setProperty("senzing.path", install.root().toString());
        System.setProperty("senzing.resource.dir", "");

        SzInstallLocations result = SzInstallLocations.findLocations();
        assertEquals(install.resourceDir().toFile().getCanonicalFile(),
                     result.getResourceDirectory().getCanonicalFile());
    }

    /**
     * Empty {@code senzing.config.dir} is normalized to null, so the
     * implementation falls back to {@code <install>/etc}.
     */
    @Test
    public void emptyConfigDirSystemPropertyFallsBackToDefault()
        throws Exception
    {
        System.setProperty("senzing.path", install.root().toString());
        System.setProperty("senzing.config.dir", "");

        SzInstallLocations result = SzInstallLocations.findLocations();
        assertEquals(install.configDir().toFile().getCanonicalFile(),
                     result.getConfigDirectory().getCanonicalFile());
    }

    // -------------------------------------------------------------------
    // Dev-build detection and missing-file errors
    // -------------------------------------------------------------------

    /**
     * When the install directory is named {@code "dist"},
     * {@link SzInstallLocations#isDevelopmentBuild()} must return
     * {@code true}.
     */
    @Test
    public void isDevelopmentBuildTrueWhenInstallDirNamedDist()
        throws Exception
    {
        // Build a parallel fake install whose install dir is "dist"
        // instead of "er".
        Path devRoot = Files.createTempDirectory("dev-build-");
        Files.createDirectories(devRoot.resolve("dist/etc"));
        writeRequiredConfigFiles(devRoot.resolve("dist/etc"));
        Files.createDirectories(devRoot.resolve("dist/resources"));
        Files.createDirectories(devRoot.resolve("data"));
        try {
            // The implementation derives installDir as
            // <senzingPath>/er, so "dist" naming must be picked up via a
            // direct file pointing at "dist". Symlink "er" -> "dist" so
            // the fake install's er/ resolves to dist/.
            try {
                Files.createSymbolicLink(devRoot.resolve("er"),
                                         devRoot.resolve("dist"));
            } catch (UnsupportedOperationException | FileSystemException e) {
                // Filesystems that don't support symlinks (e.g. some CI
                // environments) make this assertion impossible; skip
                // gracefully.
                org.junit.jupiter.api.Assumptions.assumeTrue(
                    false, "Filesystem does not support symbolic links");
            }

            System.setProperty("senzing.path", devRoot.toString());
            SzInstallLocations result = SzInstallLocations.findLocations();

            // The discovered installDir is the symlink's target, "dist".
            assertEquals(
                "dist",
                result.getInstallDirectory().getCanonicalFile().getName(),
                "installDir resolved through symlink should be "
                + "named 'dist'");
            assertTrue(
                result.isDevelopmentBuild(),
                "Install dir named 'dist' must mark"
                + " isDevelopmentBuild() = true");
        } finally {
            deleteRecursively(devRoot);
        }
    }

    /**
     * Validates {@link SzInstallLocations#findLocations()} against REAL Senzing
     * installations, so a required-file list that has fallen behind what
     * Senzing actually ships is caught here rather than by a consumer's build.
     *
     * <p>This is the only test in this class that can catch that. Every other
     * one builds its fixture from {@link
     * SzInstallLocations#REQUIRED_CONFIG_FILES}, so they verify the validation
     * MECHANISM while following whatever the list says. They cannot tell a list
     * that matches Senzing from one that does not. Twice now the list has been
     * wrong and a release shipped before anyone noticed: {@code
     * cfgVariant.json} was dropped by Senzing 4.5.0, and {@code
     * defaultGNRCP.config} by 4.6.0.
     *
     * <p>Point it at installations with either the {@code
     * senzing.test.install.roots} system property or the {@code
     * SENZING_TEST_INSTALL_ROOTS} environment variable, as a
     * {@link File#pathSeparator}-delimited list. Each entry may be an
     * installation root (one holding {@code er/}) or a directory CONTAINING
     * several, which is the usual layout for a tree of SDK releases. If neither
     * is set, {@code SENZING_PATH} is used when present.
     *
     * <p>The test SKIPS when no installation is found, which is still the
     * normal outcome on a developer machine. In CI the {@code
     * senzing-install-check} job installs the SDK and sets the variable, and
     * fails the build if this test skipped rather than ran.
     */
    @Test
    public void findLocationsAcceptsRealSenzingInstalls()
        throws Exception
    {
        List<File> installs = discoverRealInstalls();
        assumeTrue(
            !installs.isEmpty(),
            "No Senzing installation found. Set senzing.test.install.roots "
            + "or SENZING_TEST_INSTALL_ROOTS to a " + File.pathSeparator
            + "-delimited list of installation roots "
            + "(or directories containing them) to run this check.");

        List<String> failures = new LinkedList<>();
        for (File root : installs) {
            System.setProperty("senzing.path", root.getCanonicalPath());
            try {
                SzInstallLocations locations
                    = SzInstallLocations.findLocations();
                if (locations.getConfigDirectory() == null) {
                    failures.add(describeInstall(root)
                                 + ": no config directory resolved");
                }
            } catch (Exception e) {
                String detail = e.getMessage();
                if (detail != null) {
                    detail = detail.split("\n")[0];
                }
                failures.add(describeInstall(root) + ": " + detail);
            } finally {
                System.clearProperty("senzing.path");
            }
        }

        assertTrue(
            failures.isEmpty(),
            "findLocations() rejected " + failures.size() + " of "
            + installs.size() + " real Senzing installation(s). The required "
            + "config file list is probably out of step with what Senzing "
            + "ships:\n    " + String.join("\n    ", failures));
    }

    /**
     * Returns every Senzing installation discoverable from the configured
     * roots. An entry that is itself an installation is taken as one; otherwise
     * its immediate subdirectories are scanned. A directory counts as an
     * installation when it holds an {@code er} subdirectory.
     *
     * @return The installations found, possibly empty.
     */
    private static List<File> discoverRealInstalls()
    {
        String configured = System.getProperty("senzing.test.install.roots");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("SENZING_TEST_INSTALL_ROOTS");
        }
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("SENZING_PATH");
        }
        List<File> found = new LinkedList<>();
        if (configured == null || configured.isBlank()) return found;
        for (String part : configured.split(File.pathSeparator)) {
            File entry = new File(part.trim());
            if (!entry.isDirectory()) continue;
            if (new File(entry, "er").isDirectory()) {
                found.add(entry);
                continue;
            }
            File[] children = entry.listFiles(File::isDirectory);
            if (children == null) continue;
            for (File child : children) {
                if (new File(child, "er").isDirectory()) {
                    found.add(child);
                }
            }
        }
        return found;
    }

    /**
     * Describes an installation for a failure message, naming its build version
     * when one can be read so the report says WHICH build broke.
     *
     * @param root The installation root.
     *
     * @return A short description.
     */
    private static String describeInstall(File root)
    {
        File versionFile
            = new File(new File(root, "er"), "szBuildVersion.json");
        if (versionFile.isFile()) {
            try {
                String text = Files.readString(versionFile.toPath());
                Matcher matcher
                    = Pattern.compile("\"BUILD_VERSION\"\\s*:\\s*\"([^\"]+)\"")
                             .matcher(text);
                if (matcher.find()) {
                    return matcher.group(1) + " (" + root.getName() + ")";
                }
            } catch (IOException ignored) {
                // fall through to the directory name
            }
        }
        return root.getName();
    }

    /**
     * Pins the CONTENTS of
     * {@link SzInstallLocations#REQUIRED_CONFIG_FILES}.
     *
     * <p>Every other test here is driven from that constant, so they
     * verify the validation MECHANISM while following whatever the list happens
     * to say. That is what stops them drifting from production, but it also
     * means none of them can tell a correct list from a wrong one. This test is
     * the one that can.
     *
     * <p>It exists because a wrong list is exactly the defect that
     * shipped: 4.0.2 required {@code cfgVariant.json}, which Senzing 4.5.0
     * stopped installing, and every Senzing 4.5.0+ installation was rejected.
     * Senzing confirmed these four files remain installed.
     */
    @Test
    public void requiredConfigFilesAreTheExpectedFiles()
    {
        assertArrayEquals(
            new String[] { "customGn.txt", "customSn.txt", "customOn.txt" },
            SzInstallLocations.REQUIRED_CONFIG_FILES,
            "The required config file list changed. If Senzing changed "
            + "what it installs this is correct, but update the "
            + "CHANGELOG and confirm the new list with Senzing first.");

        // Files Senzing has stopped shipping. Requiring one again would
        // reject a valid installation, which is how both of these were
        // found -- each only after a release had gone out.
        for (String withdrawn
                : new String[] { "cfgVariant.json", "defaultGNRCP.config" })
        {
            for (String fileName : SzInstallLocations.REQUIRED_CONFIG_FILES) {
                assertNotEquals(
                    withdrawn,
                    fileName,
                    withdrawn + " must not be required again -- Senzing no "
                    + "longer installs it.");
            }
        }
    }

    /**
     * Writes the config files that {@link SzInstallLocations} requires in order
     * to consider a config directory valid.
     *
     * <p>Driven from {@link SzInstallLocations#REQUIRED_CONFIG_FILES} --
     * the list the production check actually reads -- so these fixtures cannot
     * drift from it. An earlier version of this helper copied the list into the
     * test tree and could not honestly make that claim.
     *
     * @param configDir The directory to populate.
     *
     * @throws IOException If a file could not be written.
     */
    private static void writeRequiredConfigFiles(Path configDir)
        throws IOException
    {
        for (String fileName : SzInstallLocations.REQUIRED_CONFIG_FILES) {
            Files.writeString(configDir.resolve(fileName), "FAKE\n");
        }
    }

    /**
     * If the config directory exists but is missing the required config files
     * (and the support dir does not have them either),
     * {@code findLocations} must throw {@link IllegalStateException}
     * naming every missing file.
     */
    @Test
    public void missingConfigFilesThrows()
        throws Exception
    {
        // Build a fake install with an EMPTY config dir.
        Path root = Files.createTempDirectory("missing-cfg-");
        Files.createDirectories(root.resolve("er/etc"));
        Files.createDirectories(root.resolve("er/resources"));
        Files.createDirectories(root.resolve("data"));
        // NOTE: deliberately omit the required files under er/etc and data/.
        try {
            System.setProperty("senzing.path", root.toString());

            new SystemErr().execute(() -> {
                IllegalStateException ise = assertThrows(
                    IllegalStateException.class,
                    SzInstallLocations::findLocations);
                for (String fileName
                        : SzInstallLocations.REQUIRED_CONFIG_FILES)
                {
                    assertTrue(
                        ise.getMessage().contains(fileName),
                        "Error message must name the missing file " + fileName
                        + ": " + ise.getMessage());
                }
            });
        } finally {
            deleteRecursively(root);
        }
    }

    /**
     * A required file may be satisfied from the SUPPORT
     * directory rather than the config directory, so an install
     * that splits them between the two must still validate.
     *
     * <p>The check reads {@code !configFile.exists() && !supportFile.exists()},
     * and every other test here puts all four files in the config directory,
     * leaving the support-directory half of that condition unexercised. A check
     * that consulted only the config directory would pass all of them.
     */
    @Test
    public void requiredFilesMaySplitAcrossConfigAndSupportDirs()
        throws Exception
    {
        Path root = Files.createTempDirectory("split-cfg-");
        Path etc = root.resolve("er/etc");
        Path data = root.resolve("data");
        Files.createDirectories(etc);
        Files.createDirectories(data);
        Files.createDirectories(root.resolve("er/resources"));

        String[] required = SzInstallLocations.REQUIRED_CONFIG_FILES;
        // First half in the config dir, remainder in the support dir.
        int split = required.length / 2;
        for (int index = 0; index < required.length; index++) {
            Path target = (index < split) ? etc : data;
            Files.writeString(target.resolve(required[index]), "FAKE\n");
        }
        try {
            System.setProperty("senzing.path", root.toString());

            SzInstallLocations result = SzInstallLocations.findLocations();
            assertNotNull(
                result,
                "An install splitting the required files between the "
                + "config and support directories must validate");
            assertEquals(etc.toFile().getCanonicalFile(),
                         result.getConfigDirectory().getCanonicalFile(),
                         "Config directory should still be er/etc");
        } finally {
            deleteRecursively(root);
        }
    }

    /**
     * A config directory holding only SOME of the required files must still be
     * rejected, and the message must name the ones that are absent rather than
     * the ones that are present.
     *
     * <p>Without this, a check that passed on the first file found would
     * look correct against both the all-present and none-present cases above
     * while silently accepting a partial install.
     */
    @Test
    public void partialConfigFilesThrows()
        throws Exception
    {
        Path root = Files.createTempDirectory("partial-cfg-");
        Files.createDirectories(root.resolve("er/etc"));
        Files.createDirectories(root.resolve("er/resources"));
        Files.createDirectories(root.resolve("data"));
        String present = SzInstallLocations.REQUIRED_CONFIG_FILES[0];
        Files.writeString(root.resolve("er/etc").resolve(present), "FAKE\n");
        try {
            System.setProperty("senzing.path", root.toString());

            new SystemErr().execute(() -> {
                IllegalStateException ise = assertThrows(
                    IllegalStateException.class,
                    SzInstallLocations::findLocations);
                String message = ise.getMessage();
                assertFalse(
                    message.contains(present),
                    "Present file must not be reported missing: " + message);
                for (String fileName
                        : SzInstallLocations.REQUIRED_CONFIG_FILES)
                {
                    if (fileName.equals(present)) continue;
                    assertTrue(
                        message.contains(fileName),
                        "Absent file " + fileName
                        + " must be reported: " + message);
                }
            });
        } finally {
            deleteRecursively(root);
        }
    }

    /**
     * If {@code senzing.path} points at a non-existent directory, the
     * implementation sets {@code senzingDir = null} and then derives
     * {@code installDir = new File(null, "er")} which fails the
     * {@code installDir.exists()} check, throwing
     * {@link IllegalStateException}.
     */
    @Test
    public void senzingPathNonExistentDirectoryThrows()
        throws Exception
    {
        Path nonexistent = Files.createTempDirectory("nonexistent-parent-")
                                .resolve("never-created");
        System.setProperty("senzing.path", nonexistent.toString());

        new SystemErr().execute(() -> {
            assertThrows(IllegalStateException.class,
                         SzInstallLocations::findLocations);
        });
    }

    // -------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------

    private static void deleteRecursively(Path dir)
        throws IOException
    {
        if (dir == null || !Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }
}
