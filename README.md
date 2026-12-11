# Morning Brief TV

A home screen app for an Amazon Fire TV: a large preview of the focused item, a slim
"morning brief" bar, your apps, new videos from YouTube channels, and news headlines.

This project holds code only. Personal content (the brief, topics, channels, settings) is
kept in private storage that the TV reads after signing in, and is not part of this project.

Each change to `main` is built by GitHub Actions and published as the latest release;
the app on the TV checks for it and offers to install it.
