import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.requests.ErrorResponse;

import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class Bot extends ListenerAdapter {

    private final WeatherService weather = new WeatherService();

    private final WeatherScheduler scheduler = new WeatherScheduler();

    // Separate worker threads for blocking weather API requests.
    private final ExecutorService weatherWorkers =
            Executors.newFixedThreadPool(4);

    // Only needed when multiple locations match a search.
    private final Map<String, PendingForm> pendingForms =
            new ConcurrentHashMap<>();

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    private static final String MODAL_PREFIX =
            "form:weather-modal:";

    private static final int MAX_DELAY_MINUTES = 1440;

    public static void main(String[] args) {

        String token = System.getenv("TOKEN");

        Bot bot = new Bot();

        JDABuilder.createDefault(token)
                .addEventListeners(bot)
                .build();

        Runtime.getRuntime().addShutdownHook(
                new Thread(() -> {
                    bot.scheduler.shutdown();
                    bot.weatherWorkers.shutdown();
                })
        );
    }

    // ---------- Command Registration ----------

    @Override
    public void onReady(ReadyEvent event) {

        JDA jda = event.getJDA();

        jda.updateCommands()
                .addCommands(
                        Commands.slash(
                                "ping",
                                "Replies with Pong!"
                        ),

                        Commands.slash(
                                        "form",
                                        "Configure your weather notifications"
                                )
                                .addOptions(
                                        new OptionData(
                                                OptionType.INTEGER,
                                                "one-time",
                                                "Send one weather DM after this many minutes",
                                                false
                                        )
                                                .setMinValue(1)
                                                .setMaxValue(MAX_DELAY_MINUTES)
                                )
                )
                .queue();

        // Start the scheduler when Discord is ready.
        scheduler.start(job -> {

            sendWeatherDM(jda, job)
                    .whenComplete((ignored, error) -> {

                        if (error == null) {

                            System.out.println(
                                    "[Scheduler] Successfully delivered job "
                                            + job.jobId()
                            );

                        } else {

                            System.err.println(
                                    "[Scheduler] Failed to deliver job "
                                            + job.jobId()
                                            + " to user "
                                            + job.userId()
                            );

                            unwrapError(error).printStackTrace();
                        }
                    });
        });
    }

    // ---------- Slash Commands ----------

    @Override
    public void onSlashCommandInteraction(
            SlashCommandInteractionEvent event) {

        if (event.getName().equals("ping")) {

            event.reply("Pong!")
                    .setEphemeral(true)
                    .queue();

            return;
        }

        if (!event.getName().equals("form")) {
            return;
        }

        OptionMapping oneTimeOption =
                event.getOption("one-time");

        Instant dueAt = null;

        // Calculate the requested delivery timestamp if the
        // optional one-time parameter is present.
        if (oneTimeOption != null) {

            long delayMinutes = oneTimeOption.getAsLong();

            if (delayMinutes < 1
                    || delayMinutes > MAX_DELAY_MINUTES) {

                event.reply(
                                "The delay must be between 1 and "
                                        + MAX_DELAY_MINUTES
                                        + " minutes."
                        )
                        .setEphemeral(true)
                        .queue();

                return;
            }

            // The countdown starts when the slash command
            // was invoked, not when the modal is submitted.
            dueAt = event.getTimeCreated()
                    .toInstant()
                    .plus(delayMinutes, ChronoUnit.MINUTES);
        }

        event.replyModal(createWeatherModal(dueAt))
                .queue();
    }

    // ---------- Weather Configuration Modal ----------

    private Modal createWeatherModal(Instant dueAt) {

        // Store the requested delivery timestamp in the modal ID.
        // "now" indicates immediate delivery.
        String modalId = MODAL_PREFIX
                + (dueAt == null
                ? "now"
                : dueAt.toEpochMilli());

        // Location: city name or ZIP code.
        TextInput locationInput = TextInput.create(
                        "location",
                        TextInputStyle.SHORT
                )
                .setPlaceholder("Sacramento, CA or 95814")
                .setMinLength(2)
                .setMaxLength(100)
                .setRequired(true)
                .build();

        // Hours: 1 through 12.
        StringSelectMenu.Builder hourBuilder =
                StringSelectMenu.create("hour")
                        .setPlaceholder("Choose an hour")
                        .setRequired(true)
                        .setRequiredRange(1, 1);

        for (int i = 1; i <= 12; i++) {

            hourBuilder.addOption(
                    String.valueOf(i),
                    String.valueOf(i)
            );
        }

        StringSelectMenu hourMenu = hourBuilder
                .setDefaultValues("7")
                .build();

        // Minutes: 15-minute increments.
        StringSelectMenu minuteMenu =
                StringSelectMenu.create("minute")
                        .setPlaceholder("Choose minutes")
                        .setRequired(true)
                        .setRequiredRange(1, 1)
                        .addOption("00", "00")
                        .addOption("15", "15")
                        .addOption("30", "30")
                        .addOption("45", "45")
                        .setDefaultValues("00")
                        .build();

        // AM / PM.
        StringSelectMenu periodMenu =
                StringSelectMenu.create("period")
                        .setPlaceholder("Choose AM or PM")
                        .setRequired(true)
                        .setRequiredRange(1, 1)
                        .addOption("AM", "AM")
                        .addOption("PM", "PM")
                        .setDefaultValues("AM")
                        .build();

        // Temperature units.
        StringSelectMenu unitsMenu =
                StringSelectMenu.create("units")
                        .setPlaceholder("Choose temperature units")
                        .setRequired(true)
                        .setRequiredRange(1, 1)
                        .addOption("Fahrenheit (\u00b0F)", "\u00b0F")
                        .addOption("Celsius (\u00b0C)", "\u00b0C")
                        .setDefaultValues("\u00b0F")
                        .build();

        String title = dueAt == null
                ? "Weather Notification Setup"
                : "One-Time Weather Notification";

        // Discord allows five top-level modal components.
        return Modal.create(modalId, title)
                .addComponents(
                        Label.of("City or ZIP Code", locationInput),
                        Label.of("Hour", hourMenu),
                        Label.of("Minutes", minuteMenu),
                        Label.of("AM / PM", periodMenu),
                        Label.of("Temperature Units", unitsMenu)
                )
                .build();
    }

    // ---------- Modal Submission ----------

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {

        String modalId = event.getModalId();

        if (!modalId.startsWith(MODAL_PREFIX)) {
            return;
        }

        // Recover the requested delivery timestamp.
        String deliveryValue =
                modalId.substring(MODAL_PREFIX.length());

        Instant dueAt;

        try {

            dueAt = deliveryValue.equals("now")
                    ? null
                    : Instant.ofEpochMilli(
                    Long.parseLong(deliveryValue)
            );

        } catch (Exception e) {

            event.reply(
                            "Invalid notification time. "
                                    + "Run `/form` again."
                    )
                    .setEphemeral(true)
                    .queue();

            return;
        }

        String locationQuery = event.getValue("location")
                .getAsString()
                .trim();

        int hour = Integer.parseInt(
                event.getValue("hour")
                        .getAsStringList()
                        .get(0)
        );

        int minute = Integer.parseInt(
                event.getValue("minute")
                        .getAsStringList()
                        .get(0)
        );

        String period = event.getValue("period")
                .getAsStringList()
                .get(0);

        String units = event.getValue("units")
                .getAsStringList()
                .get(0);

        // Validate location input.
        if (locationQuery.length() < 2) {

            event.reply("Please enter a city or ZIP code.")
                    .setEphemeral(true)
                    .queue();

            return;
        }

        // Entirely numeric inputs must be five-digit ZIP codes.
        if (locationQuery.matches("[0-9]+")
                && !locationQuery.matches("[0-9]{5}")) {

            event.reply(
                            "Please enter a valid five-digit ZIP code."
                    )
                    .setEphemeral(true)
                    .queue();

            return;
        }

        // Convert 12-hour input into Java LocalTime.
        int hour24 = (hour % 12)
                + (period.equals("PM") ? 12 : 0);

        LocalTime notificationTime =
                LocalTime.of(hour24, minute);

        long userId = event.getUser().getIdLong();

        long jobId = event.getIdLong();

        String searchId =
                "form:location:" + event.getId();

        JDA jda = event.getJDA();

        // Acknowledge before making HTTP requests.
        event.deferReply(true).queue(hook -> {

            CompletableFuture.runAsync(() -> {

                try {

                    List<WeatherService.Location> locations =
                            weather.searchLocations(locationQuery);

                    // No locations found.
                    if (locations.isEmpty()) {

                        hook.editOriginal(
                                "Couldn't find a matching US location.\n\n"
                                        + "Try entering a city and state "
                                        + "or a five-digit ZIP code.\n"
                                        + "Run `/form` to try again."
                        ).queue();

                        return;
                    }

                    PendingForm pending = new PendingForm(
                            jobId,
                            userId,
                            List.copyOf(locations),
                            notificationTime,
                            units,
                            dueAt
                    );

                    // Exactly one matching location.
                    if (locations.size() == 1) {

                        finishForm(
                                hook,
                                jda,
                                pending,
                                locations.get(0)
                        );

                        return;
                    }

                    // Multiple matching locations.
                    showLocationChoices(
                            hook,
                            searchId,
                            pending
                    );

                } catch (Exception e) {

                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }

                    hook.editOriginal(
                            "Couldn't look up your location right now. "
                                    + "Run `/form` to try again."
                    ).queue();

                    e.printStackTrace();
                }

            }, weatherWorkers);
        });
    }

    // ---------- Location Selection ----------

    private void showLocationChoices(
            InteractionHook hook,
            String searchId,
            PendingForm pending) {

        pendingForms.put(searchId, pending);

        // Expire unused location selections after 15 minutes.
        CompletableFuture.delayedExecutor(
                15,
                TimeUnit.MINUTES
        ).execute(() -> pendingForms.remove(searchId, pending));

        StringSelectMenu.Builder locationMenu =
                StringSelectMenu.create(searchId)
                        .setPlaceholder("Choose your location")
                        .setRequiredRange(1, 1);

        for (int i = 0; i < pending.locations().size(); i++) {

            WeatherService.Location location =
                    pending.locations().get(i);

            String label = location.name();

            // Include county when available to help
            // distinguish similarly named locations.
            if (!location.county().isBlank()) {

                label += " (" + location.county() + ")";
            }

            // Discord limits option labels to 100 characters.
            if (label.length() > 100) {

                label = label.substring(0, 97) + "...";
            }

            locationMenu.addOption(
                    label,
                    String.valueOf(i)
            );
        }

        String message =
                "**Multiple locations found**\n\n"
                        + "Please select the correct location below.\n\n"
                        + "**Daily time preference:** "
                        + pending.notificationTime().format(TIME_FORMAT)
                        + "\n"
                        + "**Temperature units:** "
                        + pending.units();

        if (pending.dueAt() != null) {

            message += "\n**One-time delivery:** "
                    + discordTimestamp(pending.dueAt(), "F");
        }

        hook.editOriginal(message)
                .setComponents(
                        ActionRow.of(locationMenu.build())
                )
                .queue(
                        ignored -> {},
                        error -> {

                            pendingForms.remove(searchId, pending);

                            error.printStackTrace();
                        }
                );
    }

    // ---------- Location Dropdown Interaction ----------

    @Override
    public void onStringSelectInteraction(
            StringSelectInteractionEvent event) {

        String componentId = event.getComponentId();

        if (!componentId.startsWith("form:location:")) {
            return;
        }

        PendingForm pending = pendingForms.get(componentId);

        if (pending == null) {

            event.reply(
                            "This location selection has expired. "
                                    + "Run `/form` to start again."
                    )
                    .setEphemeral(true)
                    .queue();

            return;
        }

        // Verify that the form belongs to this user.
        if (pending.userId() != event.getUser().getIdLong()) {

            event.reply("This form belongs to another user.")
                    .setEphemeral(true)
                    .queue();

            return;
        }

        int selectedIndex;

        try {

            selectedIndex = Integer.parseInt(
                    event.getValues().get(0)
            );

        } catch (NumberFormatException e) {

            event.reply("Invalid location selection.")
                    .setEphemeral(true)
                    .queue();

            return;
        }

        if (selectedIndex < 0
                || selectedIndex >= pending.locations().size()) {

            event.reply("Invalid location selection.")
                    .setEphemeral(true)
                    .queue();

            return;
        }

        // Prevent duplicate submissions.
        if (!pendingForms.remove(componentId, pending)) {

            event.reply(
                            "This form has already been submitted."
                    )
                    .setEphemeral(true)
                    .queue();

            return;
        }

        WeatherService.Location selectedLocation =
                pending.locations().get(selectedIndex);

        event.deferEdit().queue(hook -> {

            finishForm(
                    hook,
                    event.getJDA(),
                    pending,
                    selectedLocation
            );
        });
    }

    // ---------- Complete Form ----------

    private void finishForm(
            InteractionHook hook,
            JDA jda,
            PendingForm pending,
            WeatherService.Location location) {

        // Both immediate and scheduled notifications
        // use the same job data structure.
        WeatherScheduler.Job job =
                new WeatherScheduler.Job(
                        pending.jobId(),
                        pending.userId(),
                        location,
                        pending.notificationTime(),
                        pending.units(),
                        pending.dueAt() == null
                                ? Instant.now()
                                : pending.dueAt()
                );

        // No one-time parameter:
        // retain the existing immediate delivery behavior.
        if (pending.dueAt() == null) {

            hook.editOriginal(
                            "Retrieving your weather forecast..."
                    )
                    .setComponents()
                    .queue();

            sendWeatherDM(jda, job)
                    .whenComplete((ignored, error) -> {

                        if (error == null) {

                            hook.editOriginal(
                                            "\u2705 Your weather forecast "
                                                    + "has been sent to your DMs!"
                                    )
                                    .setComponents()
                                    .queue();

                        } else {

                            handleDMFailure(hook, error);
                        }
                    });

            return;
        }

        // One-time parameter:
        // add the job to the scheduler instead of sending now.
        scheduler.schedule(job);

        String deliveryTime;

        if (job.dueAt().isAfter(Instant.now())) {

            deliveryTime =
                    discordTimestamp(job.dueAt(), "F")
                            + "\n"
                            + discordTimestamp(job.dueAt(), "R");

        } else {

            deliveryTime =
                    "As soon as possible "
                            + "(the requested time has already passed)";
        }

        String message =
                "\u2705 **Weather Notification Scheduled**\n\n"
                        + "**Location:** "
                        + formatLocation(location) + "\n"
                        + "**Delivery:** "
                        + deliveryTime + "\n"
                        + "**Temperature units:** "
                        + pending.units() + "\n\n"
                        + "Your weather forecast will be sent "
                        + "directly to your DMs.\n\n"
                        + "*This is a one-time notification.*";

        hook.editOriginal(message)
                .setComponents()
                .queue();
    }

    // ---------- Discord Timestamp Formatting ----------

    private static String discordTimestamp(
            Instant time,
            String style) {

        return "<t:"
                + time.getEpochSecond()
                + ":"
                + style
                + ">";
    }

    // ---------- Location Formatting ----------

    private static String formatLocation(
            WeatherService.Location location) {

        String name = location.name();

        if (location.zipCode() != null) {

            name += " (" + location.zipCode() + ")";
        }

        return name;
    }

    // ---------- Weather DM Delivery ----------

    // Independent of Discord interaction hooks.
    // Can be called by a command or by the scheduler.
    private CompletableFuture<Void> sendWeatherDM(
            JDA jda,
            WeatherScheduler.Job job) {

        // Retrieve fresh weather only when delivery is requested.
        return CompletableFuture.supplyAsync(() -> {

                    try {

                        WeatherService.Forecast forecast =
                                weather.getForecast(job.location());

                        return "\u2600\uFE0F **Your Daily Weather Forecast**\n\n"
                                + "**Location:** "
                                + formatLocation(job.location()) + "\n"
                                + "**Daily time preference:** "
                                + job.notificationTime().format(TIME_FORMAT)
                                + "\n"
                                + "**Timezone:** "
                                + job.location().timezone() + "\n"
                                + "**Temperature units:** "
                                + job.units() + "\n\n"
                                + WeatherService.format(
                                forecast,
                                job.units(),
                                job.location().name()
                        )
                                + "\n\n"
                                + "*Daily recurring notifications "
                                + "are not enabled yet.*";

                    } catch (InterruptedException e) {

                        Thread.currentThread().interrupt();

                        throw new CompletionException(e);

                    } catch (Exception e) {

                        throw new CompletionException(e);
                    }

                }, weatherWorkers)

                // Retrieve the Discord user by their stored ID.
                // No active interaction event is required.
                .thenCompose(message ->

                        jda.retrieveUserById(job.userId())
                                .flatMap(User::openPrivateChannel)
                                .flatMap(
                                        channel -> channel.sendMessage(message)
                                )
                                .submit()
                )

                // Delete previous DMs only after the new one
                // has been sent successfully.
                .thenAccept(this::deletePreviousDMs);
    }

    // ---------- Previous DM Cleanup ----------

    private void deletePreviousDMs(Message newMessage) {

        long botId = newMessage.getJDA()
                .getSelfUser()
                .getIdLong();

        try {

            newMessage.getChannel()
                    .getIterableHistory()
                    .cache(false)
                    .forEachAsync(oldMessage -> {

                        boolean sentByBot =
                                oldMessage.getAuthor().getIdLong()
                                        == botId;

                        boolean olderMessage =
                                Long.compareUnsigned(
                                        oldMessage.getIdLong(),
                                        newMessage.getIdLong()
                                ) < 0;

                        // Only delete older messages sent by the bot.
                        // Never delete the new forecast or user messages.
                        if (sentByBot && olderMessage) {

                            oldMessage.delete().queue(
                                    ignored -> {},
                                    Throwable::printStackTrace
                            );
                        }

                        return true;
                    })
                    .exceptionally(error -> {

                        error.printStackTrace();

                        return null;
                    });

        } catch (Exception e) {

            // Cleanup failure should not mark a successfully
            // delivered weather message as failed.
            e.printStackTrace();
        }
    }

    // ---------- Error Unwrapping ----------

    private static Throwable unwrapError(Throwable error) {

        while (error instanceof CompletionException
                && error.getCause() != null) {

            error = error.getCause();
        }

        return error;
    }

    // ---------- Immediate DM Error Handling ----------

    private void handleDMFailure(
            InteractionHook hook,
            Throwable error) {

        Throwable cause = unwrapError(error);

        String message;

        if (cause instanceof ErrorResponseException exception
                && exception.getErrorResponse()
                == ErrorResponse.CANNOT_SEND_TO_USER) {

            message = "\u274C **Unable to send you a DM.**\n\n"
                    + "Please make sure your Discord privacy settings "
                    + "allow direct messages from members of this server "
                    + "and that the bot is not blocked.\n\n"
                    + "Run `/form` again after updating your settings.";

        } else {

            message = "\u274C **Couldn't deliver your weather forecast.**\n\n"
                    + "Run `/form` to try again.";

            cause.printStackTrace();
        }

        hook.editOriginal(message)
                .setComponents()
                .queue();
    }

    // ---------- Pending Form Data ----------

    private record PendingForm(
            long jobId,
            long userId,
            List<WeatherService.Location> locations,
            LocalTime notificationTime,
            String units,
            Instant dueAt
    ) {}
}