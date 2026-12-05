package dev.ubuntuvm.app;

public final class ReceiveFilesActivity extends FileTransferActivity {
    @Override protected boolean receivesFiles() { return true; }
}
