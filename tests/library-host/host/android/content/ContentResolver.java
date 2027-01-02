// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package android.content;

import android.graphics.Bitmap;
import android.net.Uri;
import android.os.CancellationSignal;
import android.util.Size;
import java.io.IOException;

public abstract class ContentResolver {
    public Bitmap loadThumbnail(Uri uri, Size size, CancellationSignal signal) throws IOException {
        return null;
    }
}
