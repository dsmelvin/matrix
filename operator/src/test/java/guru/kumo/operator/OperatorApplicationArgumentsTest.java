package guru.kumo.operator;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.shell.core.command.Command;
import org.springframework.shell.core.command.CommandOption;
import org.springframework.shell.core.command.CommandRegistry;
import org.springframework.shell.core.command.DefaultCommandParser;
import org.springframework.shell.core.command.ParsedInput;

import static org.assertj.core.api.Assertions.assertThat;

class OperatorApplicationArgumentsTest {
    private DefaultCommandParser parser;

    @BeforeEach
    void setUp() {
        CommandRegistry registry = new CommandRegistry();
        Command operatorCommand = Command.builder()
                .name("operator")
                .options(
                        CommandOption.with().shortName('e').longName("env-file").type(String.class).build(),
                        CommandOption.with().shortName('i').longName("user-prompt").type(String.class).build())
                .execute(ctx -> {
                });
        registry.registerCommand(operatorCommand);
        parser = new DefaultCommandParser(registry);
    }

    @Test
    void quotesShortOptionValueWithSpacesAndParsesViaDefaultCommandParser() {
        String[] result = OperatorApplication.withDefaultCommand(new String[]{
                "-e",
                "/Users/melvin.wu/RuckusMetadata/env-google",
                "-i",
                "digest - https://ruckus.atlassian.net/browse/ACX-141534"
        });

        assertThat(result).containsExactly(
                "operator",
                "-e",
                "/Users/melvin.wu/RuckusMetadata/env-google",
                "-i",
                "\"digest - https://ruckus.atlassian.net/browse/ACX-141534\"");

        ParsedInput parsed = parser.parse(String.join(" ", result));
        assertThat(parsed.commandName()).isEqualTo("operator");
        assertThat(parsed.arguments()).isEmpty();
        assertThat(parsed.options())
                .filteredOn(opt -> opt.shortName() == 'e')
                .singleElement()
                .extracting(CommandOption::value)
                .isEqualTo("/Users/melvin.wu/RuckusMetadata/env-google");
        assertThat(parsed.options())
                .filteredOn(opt -> opt.shortName() == 'i')
                .singleElement()
                .extracting(CommandOption::value)
                .isEqualTo("digest - https://ruckus.atlassian.net/browse/ACX-141534");
    }

    @Test
    void quotesLongOptionEqualsValueWithSpacesAndParsesViaDefaultCommandParser() {
        String[] result = OperatorApplication.withDefaultCommand(new String[]{
                "--user-prompt=digest - https://ruckus.atlassian.net/browse/ACX-141534"
        });

        assertThat(result).containsExactly(
                "operator",
                "--user-prompt=\"digest - https://ruckus.atlassian.net/browse/ACX-141534\"");

        ParsedInput parsed = parser.parse(String.join(" ", result));
        assertThat(parsed.commandName()).isEqualTo("operator");
        assertThat(parsed.arguments()).isEmpty();
        assertThat(parsed.options())
                .filteredOn(opt -> "user-prompt".equals(opt.longName()))
                .singleElement()
                .extracting(CommandOption::value)
                .isEqualTo("digest - https://ruckus.atlassian.net/browse/ACX-141534");
    }

    @Test
    void preservesAlreadyQuotedArguments() {
        String[] result = OperatorApplication.withDefaultCommand(new String[]{
                "-i",
                "\"digest - https://ruckus.atlassian.net/browse/ACX-141534\"",
                "--user-prompt=\"digest - https://ruckus.atlassian.net/browse/ACX-141534\""
        });

        assertThat(result).containsExactly(
                "operator",
                "-i",
                "\"digest - https://ruckus.atlassian.net/browse/ACX-141534\"",
                "--user-prompt=\"digest - https://ruckus.atlassian.net/browse/ACX-141534\"");

        ParsedInput parsed = parser.parse(String.join(" ", result));
        assertThat(parsed.options())
                .extracting(CommandOption::value)
                .containsExactly(
                        "digest - https://ruckus.atlassian.net/browse/ACX-141534",
                        "digest - https://ruckus.atlassian.net/browse/ACX-141534");
    }

    @Test
    void handlesExplicitOperatorAndHelpAndEmptyArgs() {
        String[] explicitOperator = OperatorApplication.withDefaultCommand(new String[]{
                "operator",
                "-i",
                "digest - https://ruckus.atlassian.net/browse/ACX-141534"
        });
        assertThat(explicitOperator).containsExactly(
                "operator",
                "-i",
                "\"digest - https://ruckus.atlassian.net/browse/ACX-141534\"");

        ParsedInput parsedExplicit = parser.parse(String.join(" ", explicitOperator));
        assertThat(parsedExplicit.commandName()).isEqualTo("operator");
        assertThat(parsedExplicit.options())
                .filteredOn(opt -> opt.shortName() == 'i')
                .singleElement()
                .extracting(CommandOption::value)
                .isEqualTo("digest - https://ruckus.atlassian.net/browse/ACX-141534");

        String[] helpArgs = OperatorApplication.withDefaultCommand(new String[]{"help", "operator"});
        assertThat(helpArgs).containsExactly("help", "operator");

        String[] emptyArgs = OperatorApplication.withDefaultCommand(new String[]{});
        assertThat(emptyArgs).containsExactly("operator");
    }
}
