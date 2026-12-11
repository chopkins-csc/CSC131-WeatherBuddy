import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.SessionResumeEvent;
import net.dv8tion.jda.api.events.session.SessionRecreateEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRemoveEvent;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.modals.Modal;

import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class Bot extends ListenerAdapter {

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final String MODAL_PREFIX = "form:weather-modal:";
    private static final int MAX_DELAY_MINUTES = 1440;

    private final WeatherService weather;
    private final WeatherScheduler scheduler;
    private final ExecutorService weatherWorkers;
    // Initialized when JDA is ready; shared across interaction threads.
    private volatile NotificationService notifications;
    private volatile SubscriptionService subscriptions;
    private final SubscriptionStore store;
    private final UnsubscribeFeedback feedback;

    // Only needed when multiple locations match a search.
    private final Map<String, PendingForm> pendingForms = new ConcurrentHashMap<>();

    public Bot(WeatherService weather, WeatherScheduler scheduler,
               ExecutorService weatherWorkers, SubscriptionStore store,
               UnsubscribeFeedback feedback) {
        this.weather = weather;
        this.scheduler = scheduler;
        this.weatherWorkers = weatherWorkers;
        this.store = store;
        this.feedback = feedback;
    }

    public static void main(String[] args) throws Exception {
        String token = System.getenv("TOKEN");
        Path database = Path.of("weatherbuddy.db");
        Bot bot = new Bot(new WeatherService(), new WeatherScheduler(),
                Executors.newFixedThreadPool(4), new SubscriptionStore(database),
                new UnsubscribeFeedback(database, UnsubscribeFeedback.MAX_FILES));

        JDABuilder.createDefault(token)
                .enableIntents(GatewayIntent.GUILD_MEMBERS)
                .addEventListeners(bot).build();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            bot.scheduler.shutdown();
            bot.weatherWorkers.shutdown();
        }));
    }

    // ---------- Command Registration ----------

    @Override
    public void onReady(ReadyEvent event) {
        if (subscriptions == null) {
            notifications = new NotificationService(event.getJDA(), weather, weatherWorkers);
            subscriptions = new SubscriptionService(event.getJDA(), store, scheduler, notifications);
            subscriptions.start();
        }

        event.getJDA().updateCommands()
                .addCommands(
                        Commands.slash("ping", "Replies with Pong!"),
                        Commands.slash("weather", "Send a weather forecast using your subscription"),
                        Commands.slash("unsubscribe", "Stop weather notifications"),
                        Commands.slash("form", "Configure your weather notifications")
                                .addOptions(new OptionData(OptionType.INTEGER, "one-time",
                                        "Send one weather DM after this many minutes", false)
                                        .setMinValue(1).setMaxValue(MAX_DELAY_MINUTES)))
                .queue();
    }

    // ---------- Slash Commands ----------

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        if (event.getName().equals("ping")) {
            event.reply("Pong!").setEphemeral(true).queue();
            return;
        }
        if (subscriptions == null) {
            event.reply("WeatherBuddy is starting. Try again shortly.").setEphemeral(true).queue();
            return;
        }
        if (event.getName().equals("weather")) {
            handleWeather(event);
            return;
        }
        if (event.getName().equals("unsubscribe")) {
            TextInput reason = TextInput.create("reason", TextInputStyle.PARAGRAPH)
                    .setPlaceholder("Tell us why you are unsubscribing (optional)")
                    .setRequired(false).setMaxLength(4000).build();
            Modal modal = Modal.create("unsubscribe:reason", "Unsubscribe from WeatherBuddy")
                    .addComponents(Label.of("Reason (optional)", reason)).build();
            event.replyModal(modal).queue();
            return;
        }
        if (!event.getName().equals("form")) {
            return;
        }

        if (!event.isFromGuild()) {
            event.reply("Run `/form` in a server with WeatherBuddy to subscribe.")
                    .setEphemeral(true).queue();
            return;
        }
        OptionMapping oneTimeOption = event.getOption("one-time");
        Instant dueAt = null;
        if (oneTimeOption != null) {
            long delayMinutes = oneTimeOption.getAsLong();
            if (delayMinutes < 1 || delayMinutes > MAX_DELAY_MINUTES) {
                event.reply("The delay must be between 1 and " + MAX_DELAY_MINUTES + " minutes.")
                        .setEphemeral(true).queue();
                return;
            }
            // Count from the original command invocation, not modal submission.
            dueAt = event.getTimeCreated().toInstant().plus(delayMinutes, ChronoUnit.MINUTES);
        }
        event.replyModal(createWeatherModal(dueAt)).queue();
    }

    // ---------- On-Demand Weather ----------

    private void handleWeather(SlashCommandInteractionEvent event) {
        long userId = event.getUser().getIdLong();
        event.deferReply(true).queue(hook -> weatherWorkers.execute(() -> {
            subscriptions.sendOnDemand(userId).whenComplete((result, error) -> {
                String message;
                if (error != null) {
                    Throwable cause = NotificationService.unwrapError(error);
                    if (cause instanceof ErrorResponseException exception
                            && exception.getErrorResponse() == ErrorResponse.CANNOT_SEND_TO_USER) {
                        message = "Could not send you a DM. Check your Discord privacy settings.";
                    } else if (cause instanceof CancellationException) {
                        message = "Your subscription changed. Run `/weather` again if still subscribed.";
                    } else {
                        message = "Could not deliver your weather forecast right now. Try again shortly.";
                        cause.printStackTrace();
                    }
                } else if (result == SubscriptionService.OnDemandResult.NO_SUBSCRIPTION) {
                    message = "You need an active subscription. Run `/form` to subscribe.";
                } else if (result == SubscriptionService.OnDemandResult.BUSY) {
                    message = "A forecast is already being prepared for you. Try again shortly.";
                } else {
                    message = "Your weather forecast has been sent to your DMs! "
                            + "Your regular notification schedule is unchanged.";
                }
                hook.editOriginal(message).queue();
            });
        }));
    }

    // ---------- Weather Configuration Modal ----------

    private Modal createWeatherModal(Instant dueAt) {
        String modalId = MODAL_PREFIX + (dueAt == null ? "subscribe" : dueAt.toEpochMilli());
        TextInput locationInput = TextInput.create("location", TextInputStyle.SHORT)
                .setPlaceholder("Sacramento, CA or 95816")
                .setMinLength(2).setMaxLength(100).setRequired(true).build();

        StringSelectMenu.Builder hourBuilder = StringSelectMenu.create("hour")
                .setPlaceholder("Choose an hour").setRequired(true).setRequiredRange(1, 1);
        // Display 12-hour labels, but store the hour in 24-hour format.
        for (int i = 0; i < 24; i++) {
            int displayHour = i % 12;
            if (displayHour == 0) {
                displayHour = 12;
            }
            String period = i < 12 ? "AM" : "PM";
            hourBuilder.addOption(displayHour + " " + period, String.valueOf(i));
        }
        StringSelectMenu hourMenu = hourBuilder.setDefaultValues("7").build();
        StringSelectMenu minuteMenu = StringSelectMenu.create("minute")
                .setPlaceholder("Choose minutes").setRequired(true).setRequiredRange(1, 1)
                .addOption("00", "00").addOption("15", "15")
                .addOption("30", "30").addOption("45", "45")
                .setDefaultValues("00").build();
        StringSelectMenu unitsMenu = StringSelectMenu.create("units")
                .setPlaceholder("Choose temperature units").setRequired(true).setRequiredRange(1, 1)
                .addOption("Fahrenheit (\u00b0F)", "\u00b0F")
                .addOption("Celsius (\u00b0C)", "\u00b0C").setDefaultValues("\u00b0F").build();

        StringSelectMenu daysMenu = StringSelectMenu.create("days")
                .setPlaceholder("Choose notification days")
                .setRequired(true).setRequiredRange(1, 7)
                .addOption("Mon", "MONDAY")
                .addOption("Tue", "TUESDAY")
                .addOption("Wed", "WEDNESDAY")
                .addOption("Thu", "THURSDAY")
                .addOption("Fri", "FRIDAY")
                .addOption("Sat", "SATURDAY")
                .addOption("Sun", "SUNDAY")
                .setDefaultValues("MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY",
                        "FRIDAY")
                .build();

        String title = dueAt == null ? "Weather Notification Setup" : "One-Time Weather Notification";
        return Modal.create(modalId, title).addComponents(
                Label.of("City or ZIP Code", locationInput),
                Label.of("Hour", hourMenu), Label.of("Minutes", minuteMenu),
                Label.of("Temperature Units", unitsMenu),
                Label.of("Notification Days", daysMenu)).build();
    }

    // ---------- Modal Submission ----------

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        String modalId = event.getModalId();
        if (subscriptions == null) {
            event.reply("WeatherBuddy is starting. Try again shortly.").setEphemeral(true).queue();
            return;
        }
        if (modalId.equals("unsubscribe:reason")) {
            handleUnsubscribe(event);
            return;
        }
        if (!modalId.startsWith(MODAL_PREFIX)) {
            return;
        }

        if (!event.isFromGuild()) {
            event.reply("Run `/form` in a server with WeatherBuddy.").setEphemeral(true).queue();
            return;
        }
        long guildId = event.getGuild().getIdLong();
        String deliveryValue = modalId.substring(MODAL_PREFIX.length());
        Instant dueAt;
        try {
            dueAt = deliveryValue.equals("subscribe") ? null
                    : Instant.ofEpochMilli(Long.parseLong(deliveryValue));
        } catch (Exception e) {
            event.reply("Invalid notification time. Run `/form` again.").setEphemeral(true).queue();
            return;
        }

        String locationQuery = event.getValue("location").getAsString().trim();
        int hour = Integer.parseInt(event.getValue("hour").getAsStringList().get(0));
        int minute = Integer.parseInt(event.getValue("minute").getAsStringList().get(0));
        String units = event.getValue("units").getAsStringList().get(0);
        List<DayOfWeek> notificationDays = new ArrayList<>();
        for (String day : event.getValue("days").getAsStringList()) {
            notificationDays.add(DayOfWeek.valueOf(day));
        }
        if (notificationDays.isEmpty()) {
            event.reply("Please choose at least one notification day.")
                    .setEphemeral(true).queue();
            return;
        }

        if (locationQuery.length() < 2) {
            event.reply("Please enter a city or ZIP code.").setEphemeral(true).queue();
            return;
        }
        if (locationQuery.matches("[0-9]+") && !locationQuery.matches("[0-9]{5}")) {
            event.reply("Please enter a valid five-digit ZIP code.").setEphemeral(true).queue();
            return;
        }

        // The hour dropdown already stores a 24-hour value.
        LocalTime notificationTime = LocalTime.of(hour, minute);
        long userId = event.getUser().getIdLong();
        long jobId = event.getIdLong();
        String searchId = "form:location:" + event.getId();

        // Acknowledge before making HTTP requests.
        event.deferReply(true).queue(hook -> {
            weatherWorkers.execute(() -> resolveLocation(hook, searchId,
                    locationQuery, jobId, userId, guildId, notificationTime, notificationDays, units, dueAt));
        });
    }

    private void resolveLocation(InteractionHook hook, String searchId,
                                 String locationQuery, long jobId, long userId, long guildId,
                                 LocalTime notificationTime, List<DayOfWeek> notificationDays,
                                 String units, Instant dueAt) {
        try {
            List<Location> locations = weather.searchLocations(locationQuery);
            if (locations.isEmpty()) {
                hook.editOriginal("Couldn't find a matching US location.\n\n"
                        + "Try entering a city and state or a five-digit ZIP code.\n"
                        + "Run `/form` to try again.").queue();
                return;
            }

            PendingForm pending = new PendingForm(jobId, userId, guildId, List.copyOf(locations),
                    notificationTime, List.copyOf(notificationDays), units, dueAt);
            if (locations.size() == 1) {
                finishForm(hook, pending, locations.get(0));
            } else {
                showLocationChoices(hook, searchId, pending);
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            hook.editOriginal("Couldn't look up your location right now. Run `/form` to try again.")
                    .queue();
            e.printStackTrace();
        }
    }

    // ---------- Location Selection ----------

    private void showLocationChoices(InteractionHook hook, String searchId, PendingForm pending) {
        pendingForms.put(searchId, pending);
        CompletableFuture.delayedExecutor(15, TimeUnit.MINUTES)
                .execute(() -> pendingForms.remove(searchId, pending));

        StringSelectMenu.Builder locationMenu = StringSelectMenu.create(searchId)
                .setPlaceholder("Choose your location").setRequiredRange(1, 1);
        for (int i = 0; i < pending.locations().size(); i++) {
            Location location = pending.locations().get(i);
            String label = location.name();
            if (!location.county().isBlank()) {
                label += " (" + location.county() + ")";
            }
            if (label.length() > 100) {
                label = label.substring(0, 97) + "...";
            }
            locationMenu.addOption(label, String.valueOf(i));
        }
        String message = "**Multiple locations found**\n\n"
                + "Please select the correct location below.\n\n"
                + "**Time preference:** " + pending.notificationTime().format(TIME_FORMAT)
                + "\n**Notification days:** " + WeatherJob.formatDays(pending.notificationDays())
                + "\n**Temperature units:** " + pending.units();
        if (pending.dueAt() != null) {
            message += "\n**One-time delivery:** " + discordTimestamp(pending.dueAt(), "F");
        }
        hook.editOriginal(message).setComponents(ActionRow.of(locationMenu.build()))
                .queue(ignored -> {}, error -> {
                    pendingForms.remove(searchId, pending);
                    error.printStackTrace();
                });
    }

    @Override
    public void onStringSelectInteraction(StringSelectInteractionEvent event) {
        String componentId = event.getComponentId();
        if (!componentId.startsWith("form:location:")) {
            return;
        }

        PendingForm pending = pendingForms.get(componentId);
        if (pending == null) {
            event.reply("This location selection has expired. Run `/form` to start again.")
                    .setEphemeral(true).queue();
            return;
        }
        if (pending.userId() != event.getUser().getIdLong()) {
            event.reply("This form belongs to another user.").setEphemeral(true).queue();
            return;
        }
        int selectedIndex;
        try {
            selectedIndex = Integer.parseInt(event.getValues().get(0));
        } catch (NumberFormatException e) {
            event.reply("Invalid location selection.").setEphemeral(true).queue();
            return;
        }
        if (selectedIndex < 0 || selectedIndex >= pending.locations().size()) {
            event.reply("Invalid location selection.").setEphemeral(true).queue();
            return;
        }
        if (!pendingForms.remove(componentId, pending)) {
            event.reply("This form has already been submitted.").setEphemeral(true).queue();
            return;
        }
        Location selectedLocation = pending.locations().get(selectedIndex);
        event.deferEdit().queue(hook -> finishForm(hook, pending, selectedLocation));
    }

    // ---------- Complete Form ----------

    private void finishForm(InteractionHook hook, PendingForm pending, Location location) {
        // Recheck membership before saving or scheduling a new request.
        subscriptions.isMember(pending.userId(), pending.guildId(), pending.jobId()).whenComplete((member, error) -> {
            if (error != null || !member) {
                hook.editOriginal("Could not confirm your server membership. Run `/form` again.")
                        .setComponents().queue();
                return;
            }
            try {
                Instant dueAt = pending.dueAt();
                boolean recurring = dueAt == null;
                if (recurring) {
                    dueAt = WeatherScheduler.nextDelivery(Instant.now(), pending.notificationTime(),
                            pending.notificationDays(), location.timezone());
                }
                WeatherJob job = new WeatherJob(pending.jobId(), pending.userId(), pending.guildId(),
                        location, pending.notificationTime(), pending.notificationDays(), pending.units(), dueAt);
                boolean saved = recurring ? subscriptions.subscribe(job) : subscriptions.scheduleTest(job);
                if (!saved) {
                    hook.editOriginal("This request is no longer active. Run `/form` again.")
                            .setComponents().queue();
                    return;
                }
                String message = recurring ? "**WeatherBuddy subscription saved!**" : "**One-time test scheduled!**";
                message += "\n\n**Location:** " + location.displayName()
                        + "\n**Timezone:** " + location.timezone()
                        + "\n**Time preference:** " + job.notificationTime().format(TIME_FORMAT)
                        + "\n**Notification days:** " + job.daysLabel()
                        + "\n**Temperature units:** " + job.units()
                        + "\n**Next delivery:** " + discordTimestamp(dueAt, "F")
                        + " (" + discordTimestamp(dueAt, "R") + ")";
                if (recurring) {
                    message += "\n\nYour forecasts will be sent by DM. Run `/weather` for an immediate forecast, `/form` to update your subscription "
                            + "or `/unsubscribe` to stop notifications.";
                } else {
                    message += "\n\n*This test does not change your recurring subscription or selected days.*";
                }
                hook.editOriginal(message).setComponents().queue();
            } catch (Exception e) {
                e.printStackTrace();
                hook.editOriginal("Could not save your settings. Check the location and try again.")
                        .setComponents().queue();
            }
        });
    }

    // ---------- Unsubscribe ----------

    private void handleUnsubscribe(ModalInteractionEvent event) {
        long userId = event.getUser().getIdLong();
        String displayName = event.getMember() == null ? event.getUser().getEffectiveName()
                : event.getMember().getEffectiveName();
        String reason = event.getValue("reason") == null ? "" : event.getValue("reason").getAsString();
        Instant time = event.getTimeCreated().toInstant();
        event.deferReply(true).queue(hook -> weatherWorkers.execute(() -> {
            try {
                boolean removed = subscriptions.unsubscribe(userId);
                if (!removed) {
                    hook.editOriginal("You have no active subscription. Pending one-time tests were canceled.").queue();
                    return;
                }
                String confirmation = "You have been unsubscribed from WeatherBuddy. "
                        + "Run `/form` if you would like to subscribe again.";
                try {
                    feedback.save(displayName, time, reason);
                } catch (Exception e) {
                    // Feedback is optional; a disk error must never undo the unsubscribe.
                    e.printStackTrace();
                    confirmation += " Your feedback could not be saved.";
                }
                hook.editOriginal(confirmation).queue();
                notifications.sendDM(userId, "You have been unsubscribed from WeatherBuddy. "
                                + "You will no longer receive scheduled weather notifications.")
                        .whenComplete((message, error) -> {
                            if (error != null) {
                                System.err.println("Could not send unsubscribe DM to " + userId);
                            }
                        });
            } catch (Exception e) {
                e.printStackTrace();
                hook.editOriginal("Could not unsubscribe right now. Please try again.").queue();
            }
        }));
    }

    @Override
    public void onSessionResume(SessionResumeEvent event) {
        if (subscriptions != null) {
            subscriptions.requestMembershipCheck();
        }
    }

    @Override
    public void onSessionRecreate(SessionRecreateEvent event) {
        if (subscriptions != null) {
            subscriptions.requestMembershipCheck();
        }
    }

    @Override
    public void onGuildMemberRemove(GuildMemberRemoveEvent event) {
        if (subscriptions != null) {
            subscriptions.memberRemoved(event.getUser().getIdLong(), event.getGuild().getIdLong());
        }
    }

    private static String discordTimestamp(Instant time, String style) {
        return "<t:" + time.getEpochSecond() + ":" + style + ">";
    }

    private record PendingForm(long jobId, long userId, long guildId, List<Location> locations,
                               LocalTime notificationTime, List<DayOfWeek> notificationDays,
                               String units, Instant dueAt) {}
}
