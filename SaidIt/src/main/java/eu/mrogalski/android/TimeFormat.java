package eu.mrogalski.android;

import android.content.res.Resources;

import java.util.Locale;

import eu.mrogalski.saidit.R;

public class TimeFormat {
    public static void naturalLanguage(Resources resources, float secondsF, Result outResult) {
        int totalSeconds = Math.max(0, (int) Math.floor(secondsF));
        int hours = totalSeconds / 3600;
        int minutes = (totalSeconds % 3600) / 60;
        int seconds = totalSeconds % 60;

        String out = "";

        if (hours != 0) {
            outResult.count = hours;
            out += resources.getQuantityString(R.plurals.hour, hours, hours);

            if (minutes != 0) {
                out += resources.getString(R.string.minute_second_join);
                out += resources.getQuantityString(R.plurals.minute, minutes, minutes);
            }
        } else if (minutes != 0) {
            outResult.count = minutes;
            out += resources.getQuantityString(R.plurals.minute, minutes, minutes);

            if (seconds != 0) {
                out += resources.getString(R.string.minute_second_join);
                out += resources.getQuantityString(R.plurals.second, seconds, seconds);
            }
        } else {
            outResult.count = seconds;
            out += resources.getQuantityString(R.plurals.second, seconds, seconds);
        }

        outResult.text = out + ".";
    }

    public static String shortDuration(float seconds) {
        if (seconds >= 3600f) {
            int hours = Math.max(1, Math.round(seconds / 3600f));
            return hours + " h";
        }
        int minutes = Math.max(1, Math.round(seconds / 60f));
        return minutes + " min";
    }

    public static String shortTimer(float seconds) {
        int total = Math.max(0, (int) Math.floor(seconds));
        int hours = total / 3600;
        int minutes = (total % 3600) / 60;
        int secs = total % 60;
        if (hours > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs);
        }
        return String.format(Locale.US, "%d:%02d", minutes, secs);
    }

    public static class Result {
        public String text;
        public int count;
    }
}
