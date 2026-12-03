import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.modals.Modal;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

public class Bot extends ListenerAdapter {
    // Demo limitation: one active form per user.
    private final Map<Long, FormData> forms = new ConcurrentHashMap<>();
    private final WeatherService weather = new WeatherService();

    public static void main(String[] args) {
        String token = System.getenv("TOKEN");

        JDABuilder.createDefault(token)
                .addEventListeners(new Bot())
                .build();
    }

    @Override
    public void onReady(ReadyEvent event) {
        event.getJDA().updateCommands()
                .addCommands(
                        Commands.slash("ping", "Replies with Pong!"),
                        Commands.slash("form", "Fill out a weather form")
                )
                .queue();
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        if (event.getName().equals("ping")) {
            event.reply("Pong!")
                    .setEphemeral(true)
                    .queue();
            return;
        }

        if (!event.getName().equals("form")) return;

        forms.put(event.getUser().getIdLong(), new FormData(null, null, null, null));

        StringSelectMenu cityMenu = StringSelectMenu.create("form:city")
                .setPlaceholder("Choose a city")
                .addOption("Sacramento, CA", "Sacramento, CA")
                .addOption("San Francisco, CA", "San Francisco, CA")
                .addOption("Los Angeles, CA", "Los Angeles, CA")
                .build();

        StringSelectMenu timeMenu = StringSelectMenu.create("form:time")
                .setPlaceholder("Choose a time")
                .addOption("8:00 AM", "8:00 AM")
                .addOption("12:00 PM", "12:00 PM")
                .addOption("6:00 PM", "6:00 PM")
                .build();

        StringSelectMenu unitsMenu = StringSelectMenu.create("form:units")
                .setPlaceholder("Choose temperature units")
                .addOption("Fahrenheit (°F)", "°F")
                .addOption("Celsius (°C)", "°C")
                .build();

        event.reply("Choose a city, time, and temperature unit:")
                .setEphemeral(true)
                .addComponents(
                        ActionRow.of(cityMenu),
                        ActionRow.of(timeMenu),
                        ActionRow.of(unitsMenu),
                        ActionRow.of(
                                Button.secondary("form:text", "Enter text"),
                                Button.primary("form:submit", "Submit")
                        )
                )
                .queue();
    }

    @Override
    public void onStringSelectInteraction(StringSelectInteractionEvent event) {
        String componentId = event.getComponentId();
        if (!componentId.startsWith("form:")) return;

        long userId = event.getUser().getIdLong();
        String selectedValue = event.getValues().get(0);

        forms.computeIfPresent(userId, (id, oldData) -> {
            if (componentId.equals("form:city")) {
                return new FormData(selectedValue, oldData.time, oldData.units, oldData.details);
            } else if (componentId.equals("form:time")) {
                return new FormData(oldData.city, selectedValue, oldData.units, oldData.details);
            } else if (componentId.equals("form:units")) {
                return new FormData(oldData.city, oldData.time, selectedValue, oldData.details);
            }
            return oldData;
        });

        event.deferEdit().queue();
    }

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        if (event.getComponentId().equals("form:text")) {
            TextInput detailsInput = TextInput.create("details", TextInputStyle.PARAGRAPH)
                    .setPlaceholder("Enter additional details")
                    .setMaxLength(300)
                    .build();

            Modal modal = Modal.create("form:text-modal", "Add text")
                    .addComponents(Label.of("Additional details", detailsInput))
                    .build();

            event.replyModal(modal).queue();
            return;
        }

        if (!event.getComponentId().equals("form:submit")) return;

        long userId = event.getUser().getIdLong();
        FormData data = forms.get(userId);

        // details (the text box) is optional now, since the weather output only needs city/time/units
        if (data == null || data.city == null || data.time == null || data.units == null) {
            event.reply("Choose a city, time, and unit before submitting.")
                    .setEphemeral(true)
                    .queue();
            return;
        }

        // Discord wants a response within 3 seconds and the API call can take longer,
        // so acknowledge now and edit the message once the forecast comes back.
        event.deferEdit().queue();

        CompletableFuture.runAsync(() -> {
            String message;
            try {
                WeatherService.Location loc = WeatherService.lookup(data.city);
                WeatherService.Forecast forecast = weather.getForecast(loc);
                message = "Form submitted! (Scheduled DMs for **" + data.time + "** aren't hooked up yet, so this is a preview.)\n\n"
                        + WeatherService.format(forecast, data.units, data.city);
            } catch (Exception e) {
                message = "Couldn't get the weather right now. Try again in a bit.";
                e.printStackTrace();
            }
            event.getHook().editOriginal(message).setComponents().queue();
        });

        forms.remove(userId);
    }

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        if (!event.getModalId().equals("form:text-modal")) return;

        long userId = event.getUser().getIdLong();
        FormData data = forms.get(userId);

        if (data == null) {
            event.reply("Your form expired. Run `/form` to start again.")
                    .setEphemeral(true)
                    .queue();
            return;
        }

        String details = event.getValue("details").getAsString();
        forms.put(userId, new FormData(data.city, data.time, data.units, details));

        event.reply("Text saved. Return to the form and click Submit.")
                .setEphemeral(true)
                .queue();
    }

    private static class FormData {
        final String city;
        final String time;
        final String units;
        final String details;

        FormData(String city, String time, String units, String details) {
            this.city = city;
            this.time = time;
            this.units = units;
            this.details = details;
        }
    }
}
