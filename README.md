# WeatherBuddy

A Discord bot that sends personalized weather forecasts and clothing suggestions through scheduled direct messages.

- Commands: `/ping`, `/form`, `/weather`, and `/unsubscribe`
- Locations: US cities and ZIP codes
- Weather data: Open-Meteo
- Customizable notification times, days of the week, and temperature units
- Persistent subscriptions using SQLite
- Automatic unsubscription when users leave the server
- On-demand forecasts and automatic cleanup of previous bot DMs

Built with Java, JDA, Gson, and SQLite JDBC.

Set your Discord bot token in the `TOKEN` environment variable and enable the Server Members Intent in the Discord Developer Portal before running.
