package org.Cry_Legende.sHInventoryPages.history;

/** « il y a 2 h » : durée écoulée en une seule unité, avec les modèles de messages.yml (%n% = le nombre). */
public final class TimeAgo {

    private TimeAgo() {
    }

    public static String format(long elapsedMillis, String now, String minutes, String hours, String days) {
        long minutesElapsed = Math.max(0L, elapsedMillis) / 60_000L;
        if (minutesElapsed < 1) return now;
        if (minutesElapsed < 60) return minutes.replace("%n%", String.valueOf(minutesElapsed));
        long hoursElapsed = minutesElapsed / 60;
        if (hoursElapsed < 24) return hours.replace("%n%", String.valueOf(hoursElapsed));
        return days.replace("%n%", String.valueOf(hoursElapsed / 24));
    }
}
