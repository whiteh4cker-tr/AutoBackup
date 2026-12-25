package tr.alperendemir.autoBackup;

import org.apache.commons.net.ftp.FTPReply;
import org.apache.commons.net.ftp.FTPSClient;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.List;
import java.util.logging.Logger;

public class FTPUploader {
    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final String remotePath;
    private final boolean useImplicitTLS;
    private final Logger logger;

    public FTPUploader(String host, int port, String username, String password,
                       String remotePath, boolean useImplicitTLS, Logger logger) {
        this.host = host;
        this.port = port;
        this.username = username;
        this.password = password;
        this.remotePath = remotePath;
        this.useImplicitTLS = useImplicitTLS;
        this.logger = logger;
    }

    public boolean uploadBackups(List<String> backupFiles) {
        if (backupFiles == null || backupFiles.isEmpty()) {
            logger.info("No backup files to upload.");
            return true;
        }

        FTPSClient ftpsClient = new FTPSClient(useImplicitTLS);
        boolean allUploadsSuccessful = true;

        try {
            ftpsClient.setConnectTimeout(30000); // Increase connection timeout to 30s
            ftpsClient.setBufferSize(1024 * 1024); // Set socket buffer size to 1MB

            connectToServer(ftpsClient);
            prepareRemoteDirectory(ftpsClient);

            for (String backupFile : backupFiles) {
                if (!uploadSingleFile(ftpsClient, backupFile)) {
                    allUploadsSuccessful = false;
                }
            }
        } catch (IOException e) {
            logger.severe("FTP upload error: " + e.getMessage());
            allUploadsSuccessful = false;
        } finally {
            disconnectFromServer(ftpsClient);
        }

        return allUploadsSuccessful;
    }

    private void connectToServer(FTPSClient ftpsClient) throws IOException {
        logger.info("Connecting to FTP server...");
        ftpsClient.connect(host, port);

        if (!FTPReply.isPositiveCompletion(ftpsClient.getReplyCode())) {
            throw new IOException("FTP server refused connection. Reply code: " + ftpsClient.getReplyCode());
        }

        if (!ftpsClient.login(username, password)) {
            throw new IOException("FTP login failed. Check username/password. Reply code: " + ftpsClient.getReplyCode());
        }

        ftpsClient.execPBSZ(0); // Protection buffer size
        if (!FTPReply.isPositiveCompletion(ftpsClient.getReplyCode())) {
            throw new IOException("Failed to set protection buffer size (PBSZ). Reply code: " + ftpsClient.getReplyCode());
        }
        ftpsClient.execPROT("P"); // Private data channel
        if (!FTPReply.isPositiveCompletion(ftpsClient.getReplyCode())) {
            throw new IOException("Failed to enable private data channel (PROT P). Reply code: " + ftpsClient.getReplyCode());
        }
        if (!ftpsClient.setFileType(FTPSClient.BINARY_FILE_TYPE)) { // Binary mode for non-text files
            throw new IOException("Failed to set binary transfer mode. Reply code: " + ftpsClient.getReplyCode());
        }
        ftpsClient.enterLocalPassiveMode(); // Default to passive mode
        logger.info("Connected to FTP server with implicit TLS: " + useImplicitTLS);
    }

    private boolean uploadSingleFile(FTPSClient ftpsClient, String localFilePath) {
        File localFile = new File(localFilePath);
        if (!localFile.isFile()) {
            logger.severe("Backup file not found: " + localFilePath);
            return false;
        }
        String remoteFileName = localFile.getName();

        logger.info("Uploading file: " + localFilePath);
        if (uploadOnce(ftpsClient, localFile, remoteFileName)) {
            logger.info("Uploaded file successfully: " + remoteFileName);
            return true;
        }

        // Passive mode failed. Reconnect so the active-mode retry starts from a clean
        // control connection, and reopen the file stream so the retry sends the full file.
        logger.severe("Passive mode upload failed for " + remoteFileName
                + " (reply code: " + ftpsClient.getReplyCode() + "), retrying in active mode...");
        try {
            disconnectFromServer(ftpsClient);
            connectToServer(ftpsClient);
            ftpsClient.enterLocalActiveMode();
            if (uploadOnce(ftpsClient, localFile, remoteFileName)) {
                logger.info("Uploaded file successfully in active mode: " + remoteFileName);
                return true;
            }
            logger.severe("Active mode also failed for file: " + remoteFileName
                    + " (reply code: " + ftpsClient.getReplyCode() + ")");
        } catch (IOException e) {
            logger.severe("Error uploading file in active mode: " + e.getMessage());
        } finally {
            // Active mode is only a fallback for this file; keep passive mode for the rest.
            if (ftpsClient.isConnected()) {
                ftpsClient.enterLocalPassiveMode();
            }
        }
        return false;
    }

    private boolean uploadOnce(FTPSClient ftpsClient, File localFile, String remoteFileName) {
        try (FileInputStream fis = new FileInputStream(localFile)) {
            return ftpsClient.storeFile(remoteFileName, fis);
        } catch (IOException e) {
            logger.severe("Error uploading file " + remoteFileName + ": " + e.getMessage());
            return false;
        }
    }

    private void prepareRemoteDirectory(FTPSClient ftpsClient) throws IOException {
        if (ftpsClient.changeWorkingDirectory(remotePath)) {
            return;
        }

        // makeDirectory() only creates the leaf directory, so create missing parents one level at a time.
        String currentDir = ftpsClient.printWorkingDirectory();
        String base = remotePath.startsWith("/") ? "" : (currentDir == null ? "" : currentDir);
        StringBuilder path = new StringBuilder(base);

        for (String component : remotePath.split("/")) {
            if (component.isEmpty()) {
                continue;
            }
            if (path.length() > 0 && path.charAt(path.length() - 1) != '/') {
                path.append('/');
            }
            path.append(component);
            String directory = path.toString();

            if (!ftpsClient.changeWorkingDirectory(directory)) {
                if (!ftpsClient.makeDirectory(directory)) {
                    throw new IOException("Failed to create remote directory: " + directory
                            + " (reply code: " + ftpsClient.getReplyCode() + ")");
                }
                logger.info("Created remote directory: " + directory);
                if (!ftpsClient.changeWorkingDirectory(directory)) {
                    throw new IOException("Failed to change to remote directory: " + directory
                            + " (reply code: " + ftpsClient.getReplyCode() + ")");
                }
            }
        }
    }

    private void disconnectFromServer(FTPSClient ftpsClient) {
        try {
            if (ftpsClient.isConnected()) {
                ftpsClient.logout();
                logger.info("Disconnected from FTP server.");
            }
        } catch (IOException e) {
            logger.severe("Error closing FTP connection: " + e.getMessage());
        } finally {
            if (ftpsClient.isConnected()) {
                try {
                    ftpsClient.disconnect();
                } catch (IOException e) {
                    logger.severe("Error closing FTP connection: " + e.getMessage());
                }
            }
        }
    }
}
