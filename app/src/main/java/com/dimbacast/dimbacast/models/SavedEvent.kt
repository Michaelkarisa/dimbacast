package com.dimbacast.dimbacast.models

import com.dimbacast.dimbacast.stream.EncodedEventInfo
import com.dimbacast.dimbacast.stream.EventInfo

/** A saved replay-buffer snapshot that has not been turned into an .mp4 yet. */
typealias SavedEvent = EventInfo

/** An event that has been encoded to .mp4. `relativePath` is relative to the app's events folder. */
typealias EncodedEvent = EncodedEventInfo
