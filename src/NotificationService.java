import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;

import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

public class NotificationService {

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    private final JDA jda;
    private final WeatherService weather;
    private final Executor weatherWorkers;

    public NotificationService(JDA jda, WeatherService weather, Executor weatherWorkers) {
        this.jda = jda;
        this.weather = weather;
        this.weatherWorkers = weatherWorkers;
    }

    // Shared by recurring and one-time test delivery. No interaction hook is needed.
    public CompletableFuture<Void> sendWeatherDM(WeatherJob job, BooleanSupplier stillActive) {
        // Fetch weather on a worker thread, then send the message through JDA.
        CompletableFuture<String> forecast = CompletableFuture.supplyAsync(
                () -> fetchMessage(job), weatherWorkers);

        CompletableFuture<Message> sentMessage = forecast.thenCompose(
                message -> {
                    if (!stillActive.getAsBoolean()) {
                        return CompletableFuture.failedFuture(new CancellationException("Subscription canceled."));
                    }
                    return sendDM(job.userId(), message, stillActive);
                });

        return sentMessage.thenAccept(this::deletePreviousDMs);
    }

    private String fetchMessage(WeatherJob job) {
        try {
            WeatherService.Forecast forecast = weather.getForecast(job.location());
            return formatMessage(job, forecast);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CompletionException(e);
        } catch (Exception e) {
            throw new CompletionException(e);
        }
    }

    public CompletableFuture<Message> sendDM(long userId, String message) {
        return sendDM(userId, message, () -> true);
    }

    private CompletableFuture<Message> sendDM(long userId, String message, BooleanSupplier stillActive) {
        return jda.retrieveUserById(userId)
                .flatMap(User::openPrivateChannel)
                .flatMap(channel -> channel.sendMessage(message).setCheck(() -> {
                    if (!stillActive.getAsBoolean()) {
                        throw new CancellationException("Subscription canceled.");
                    }
                    return true;
                }))
                .submit();
    }

    private String formatMessage(WeatherJob job, WeatherService.Forecast forecast) {
        return "\u2600\uFE0F **Your Daily Weather Forecast**\n\n"
                + "**Location:** " + job.location().displayName() + "\n"
                + "**Time preference:** "
                + job.notificationTime().format(TIME_FORMAT) + "\n"
                + "**Notification days:** " + job.daysLabel() + "\n"
                + "**Timezone:** " + job.location().timezone() + "\n"
                + "**Temperature units:** " + job.units() + "\n\n"
                + WeatherService.format(forecast, job.units(), job.location().name());
    }

    // Only clean up after successful delivery. Preserve user messages and newer DMs.
    private void deletePreviousDMs(Message newMessage) {
        try {
            long botId = newMessage.getJDA().getSelfUser().getIdLong();
            newMessage.getChannel().getIterableHistory()
                    .cache(false)
                    .forEachAsync(oldMessage -> {
                        boolean sentByBot = oldMessage.getAuthor().getIdLong() == botId;
                        boolean olderMessage = Long.compareUnsigned(
                                oldMessage.getIdLong(), newMessage.getIdLong()) < 0;
                        if (sentByBot && olderMessage) {
                            oldMessage.delete().queue(ignored -> {}, Throwable::printStackTrace);
                        }
                        return true;
                    })
                    .exceptionally(error -> {
                        error.printStackTrace();
                        return null;
                    });
        } catch (Exception e) {
            // A cleanup failure does not turn successful delivery into a failure.
            e.printStackTrace();
        }
    }

    public static Throwable unwrapError(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) {
            error = error.getCause();
        }
        return error;
    }
}
