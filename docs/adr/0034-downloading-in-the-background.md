# ADR 0034: Downloading in the background

## Status

Proposed. Amends [the download queue](./0030-downloads-give-way-to-reading.md#running-the-queue) on Android. The queue can also run while a system job holds it.

## Context

A chapter can take longer to download than the person keeps Renkan on screen. Android can freeze the app after it leaves the screen, even while it has a connection to the process that runs a source. Android also limits when work can start and how long it can run.

## Decision

### One queue

The application owns one queue, one store and the same source sessions that reading uses. An activity on screen or a running download job lets the queue run. A job can start the application without an activity. It opens the same library and the store reconciles its files before the first download.

The job holds the queue until it has checked for work and has nothing it can download now. Between chapters the queue can have no running request for a moment. The job waits for the queue to check again before it decides to finish. On a cold start, it gives Android up to three seconds to report the default network if the first check found it unknown.

The queue follows [the network rule](./0033-downloads-on-metered-networks.md) even when Android reports that the job's network constraint is satisfied. The broker uses the default network, which can differ from the network Android offers a job. Downloads wait for a known network and, by default, for an unmetered one. If the device allows metered data, the queue passes over titles that still require an unmetered network, keeping their places. Pausing downloads on the device stops them on every network.

### Asking Android to run

After the requests are stored, Renkan asks JobScheduler for a job with a required network. It asks again when a source change or a storage check lets queued work resume. The device setting decides whether Android must wait for an unmetered network.

Scheduling the same job again would interrupt the page in progress. If that job is already running with the same network requirement, it takes the new requests and checks the queue again before finishing. Once it has finished checking and begun cleanup, a new request schedules another job.

Background work can join any running transfer with the same network requirement. It can also wait for a user-initiated transfer that Android has yet to start. A background request never cancels a pending user-initiated transfer.

When a title's rule adds requests, Renkan reads the download network setting in the same write. After the write commits, it wakes the queue and asks for background work even if the refresh was cancelled. This applies to library runs, refreshing one title and updating the listing to open a missing chapter. The download network setting applies independently of the refresh setting.

| Who starts the download | API 26–30 | API 31–33 | API 34 and later |
| --- | --- | --- | --- |
| A person in the visible app | Regular | Expedited | User-initiated data transfer |
| A rule or a notification action | Regular | Expedited | Expedited |

Only a visible app asks for a [user-initiated transfer](https://developer.android.com/develop/background-work/background-tasks/uidt). If Android refuses it as the app leaves the screen, Renkan asks for expedited work. [Expedited jobs](https://developer.android.com/reference/android/app/job/JobInfo.Builder#setExpedited(boolean)) start at API 31. If Android refuses an expedited job or stops one for quota, Renkan asks for a regular job. Android can also run a pending expedited job as regular work when quota runs out.

### Notifications

Renkan creates a downloads channel. It [gives Android the job notification](https://developer.android.com/reference/android/app/job/JobService) at each user-initiated start, before opening the library, even when notifications are denied. It uses fixed words while preparing, then the queue's counts and reasons. No title, chapter name, source or address appears. A job never asks for permission. Denying notifications can hide the notice and still lets downloads run.

All download jobs share one notification. When the last job ends, the notification stays only if a chapter needs the person's attention or the queue has finished with failures.

### Stops

When Android stops a job, it gives up its hold immediately. If nothing still lets the queue run, the queue cancels the current download. It keeps committed pages, discards the unfinished page and leaves the request queued without spending an attempt. The next download starts with the first missing page. Losing an allowed network does the same.

An interrupted job asks Android to run it again. So does a job with queued requests whose status the library could not save. The job also yields while requests wait for their retry time or a suitable network. It leaves a pause, a full device or a request waiting for the person to the queue's usual wake-ups. If a stop races the end of a job, it gets the answer the job already gave Android.

## Consequences

Android can defer regular jobs and stop them in Doze. Retry times in the queue are the earliest times a request can run. JobScheduler can make them later.

Stopping a user-initiated transfer from Android's Task Manager can end the process without a stop callback. The app cannot reschedule that transfer. Force-stop removes scheduled jobs. When the person opens Renkan again, the foreground queue checks the stored requests even if no job survives.
