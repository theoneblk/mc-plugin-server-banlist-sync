package dev.example.bansync;

import java.io.File;
import java.io.IOException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Checks config.yml before Bukkit reads it. Bukkit replaces a file it cannot
 * parse with the defaults from the jar, and saving those (as happens when a
 * server ID is generated) would erase the administrator's settings.
 */
final class ConfigFile {

    private static final Pattern LINE
            = Pattern.compile("in 'reader', line (\\d+)");

    private ConfigFile() {
    }

    /**
     * @return why the file cannot be used, or {@code null} if it can. Gives
     * line numbers only: the parser's own message quotes the lines, which may
     * hold a database password.
     */
    static String problem(File file) {
        try {
            new YamlConfiguration().load(file);

            return null;
        } catch (IOException exception) {
            return "config.yml cannot be read ("
                    + exception.getClass().getSimpleName() + ")";
        } catch (InvalidConfigurationException exception) {
            String lines = LINE.matcher(String.valueOf(exception.getMessage()))
                    .results()
                    .map(match -> match.group(1))
                    .distinct()
                    .collect(Collectors.joining(" and "));

            return "config.yml is not valid YAML"
                    + (lines.isEmpty() ? "" : ", see line " + lines);
        }
    }
}
