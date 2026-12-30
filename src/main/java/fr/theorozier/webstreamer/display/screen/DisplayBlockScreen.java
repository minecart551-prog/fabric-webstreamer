package fr.theorozier.webstreamer.display.screen;

import fr.theorozier.webstreamer.WebStreamerClientMod;
import fr.theorozier.webstreamer.display.BigTVBlock;
import fr.theorozier.webstreamer.display.BigTVBlockEntity;
import fr.theorozier.webstreamer.display.DisplayBlock;
import fr.theorozier.webstreamer.display.DisplayBlockEntity;
import fr.theorozier.webstreamer.display.DisplayNetworking;
import fr.theorozier.webstreamer.display.TVBlock;
import fr.theorozier.webstreamer.display.TVBlockEntity;
import fr.theorozier.webstreamer.display.WebDisplayPBlock;
import fr.theorozier.webstreamer.display.source.DisplaySource;
import fr.theorozier.webstreamer.display.source.RawDisplaySource;
import fr.theorozier.webstreamer.display.source.ServerDisplaySource;
import fr.theorozier.webstreamer.display.source.TwitchDisplaySource;
import fr.theorozier.webstreamer.display.source.YoutubeDisplaySource;
import fr.theorozier.webstreamer.playlist.Playlist;
import fr.theorozier.webstreamer.playlist.PlaylistQuality;
import fr.theorozier.webstreamer.server.ServerSourceRegistry;
import fr.theorozier.webstreamer.twitch.TwitchClient;
import fr.theorozier.webstreamer.youtube.YoutubeClient;
import fr.theorozier.webstreamer.util.AsyncProcessor;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.*;
import net.minecraft.screen.ScreenTexts;
import net.minecraft.text.Text;

import java.net.URISyntaxException;
import java.util.function.Consumer;
import java.util.concurrent.*;
import java.util.List;
import java.net.URI;

/**
 * <p>This screen is the GUI that the player can use to configure a display block
 * entity.</p>
 */
@Environment(EnvType.CLIENT)
public class DisplayBlockScreen extends Screen {

    private static final Text CONF_TEXT = Text.translatable("gui.webstreamer.display.conf");
    private static final Text WIDTH_TEXT = Text.translatable("gui.webstreamer.display.width");
    private static final Text HEIGHT_TEXT = Text.translatable("gui.webstreamer.display.height");
    private static final Text OFFSET_X_TEXT = Text.translatable("gui.webstreamer.display.offsetX");
    private static final Text OFFSET_Y_TEXT = Text.translatable("gui.webstreamer.display.offsetY");
    private static final Text OFFSET_Z_TEXT = Text.translatable("gui.webstreamer.display.offsetZ");
    private static final Text ROTATION_X_TEXT = Text.translatable("gui.webstreamer.display.rotationX");
    private static final Text ROTATION_Y_TEXT = Text.translatable("gui.webstreamer.display.rotationY");
    private static final Text ROTATION_Z_TEXT = Text.translatable("gui.webstreamer.display.rotationZ");
    private static final Text CURVATURE_TEXT = Text.translatable("gui.webstreamer.display.curvature");
    private static final Text SOURCE_TYPE_TEXT = Text.translatable("gui.webstreamer.display.sourceType");
    private static final Text SOURCE_TYPE_RAW_TEXT = Text.translatable("gui.webstreamer.display.sourceType.raw");
    private static final Text SOURCE_TYPE_TWITCH_TEXT = Text.translatable("gui.webstreamer.display.sourceType.twitch");
    private static final Text SOURCE_TYPE_YOUTUBE_TEXT = Text.translatable("gui.webstreamer.display.sourceType.youtube");
    private static final Text SOURCE_TYPE_SERVER_TEXT = Text.translatable("gui.webstreamer.display.sourceType.server");
    private static final Text SERVER_SOURCE_NAME_TEXT = Text.translatable("gui.webstreamer.display.serverSourceName");
    private static final Text URL_TEXT = Text.translatable("gui.webstreamer.display.url");
    private static final Text CHANNEL_TEXT = Text.translatable("gui.webstreamer.display.channel");
    private static final Text VIDEO_ID_TEXT = Text.literal("YouTube URL / Playlist URL");
    private static final Text NO_QUALITY_TEXT = Text.translatable("gui.webstreamer.display.noQuality");
    private static final Text QUALITY_TEXT = Text.translatable("gui.webstreamer.display.quality");
    private static final String AUDIO_DISTANCE_TEXT_KEY = "gui.webstreamer.display.audioDistance";
    private static final String AUDIO_VOLUME_TEXT_KEY = "gui.webstreamer.display.audioVolume";
    private static final String RENDER_DISTANCE_TEXT_KEY = "gui.webstreamer.display.renderDistance";
    private static final String BRIGHTNESS_TEXT_KEY = "gui.webstreamer.display.brightness";
    private static final String VISIBLE_SIDE_TEXT_KEY = "gui.webstreamer.display.visibleSide";

    private static final Text ERR_PENDING = Text.translatable("gui.webstreamer.display.error.pending");
    private static final Text ERR_INVALID_SIZE = Text.translatable("gui.webstreamer.display.error.invalidSize");
    private static final Text ERR_INVALID_OFFSET = Text.translatable("gui.webstreamer.display.error.invalidOffset");
    private static final Text ERR_TWITCH = Text.translatable("gui.webstreamer.display.error.twitch");
    private static final Text ERR_NO_TOKEN_TEXT = Text.translatable("gui.webstreamer.display.error.noToken");
    private static final Text ERR_CHANNEL_NOT_FOUND_TEXT = Text.translatable("gui.webstreamer.display.error.channelNotFound");
    private static final Text ERR_CHANNEL_OFFLINE_TEXT = Text.translatable("gui.webstreamer.display.error.channelOffline");
    private static final Text ERR_YOUTUBE = Text.translatable("gui.webstreamer.display.error.youtube");
    private static final Text ERR_YOUTUBE_NOT_FOUND_TEXT = Text.translatable("gui.webstreamer.display.error.youtubeNotFound");
    private static final Text ERR_YOUTUBE_UNAVAILABLE_TEXT = Text.translatable("gui.webstreamer.display.error.youtubeUnavailable");
    private static final Text ERR_YOUTUBE_NO_STREAMS_TEXT = Text.translatable("gui.webstreamer.display.error.youtubeNoStreams");
    private static final Text ERR_SERVER_NOT_FOUND_TEXT = Text.translatable("gui.webstreamer.display.error.serverNotFound");

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AsyncProcessor<String, Playlist, YoutubeClient.YoutubeException> asyncYoutubePlaylist = new AsyncProcessor<>(WebStreamerClientMod.YOUTUBE_CLIENT::requestPlaylist, false);

    /**
     * Managed directly instead of via AsyncProcessor because
     * {@link TwitchClient#requestPlaylist(String)} now returns a
     * {@link CompletableFuture}. We pull the result in {@link #tick()}
     * without blocking the GUI thread.
     */
    private String pendingTwitchChannel;
    private CompletableFuture<Playlist> twitchFuture;

    /** The block entity this screen is opened on. The following fields are temporaries to save later. */
    private final DisplayBlockEntity display;
    private final boolean fixedScaleOffset;

    private TextFieldWidget widthField, heightField, offsetXField, offsetYField, offsetZField;
    private RotationSliderWidget rotationXSlider, rotationYSlider, rotationZSlider;
    private CurvatureSliderWidget curvatureSlider;
    private BrightnessSliderWidget brightnessSlider;
    private DisplayBlockEntity.DisplaySide displaySide;
    private ButtonWidget displaySideButton;
    private AudioDistanceSliderWidget renderDistanceSlider;
    private AudioDistanceSliderWidget audioDistanceSlider;
    private AudioVolumeSliderWidget audioVolumeSlider;
    private ButtonWidget sourceTypeButton;
    private SourceType sourceType;
    private TextWidget errorText;

    private TextFieldWidget rawUriField;

    private TextFieldWidget twitchChannelField;
    private QualitySliderWidget twitchQualitySlider;
    private TextWidget twitchQualityText;
    private Playlist twitchPlaylist;
    private TwitchClient.PlaylistException twitchPlaylistExc;

    private TextFieldWidget youtubeVideoIdField;
    private QualitySliderWidget youtubeQualitySlider;
    private TextWidget youtubeQualityText;
    private Playlist youtubePlaylist;
    private YoutubeClient.YoutubeException youtubePlaylistExc;
    private ButtonWidget youtubePrevButton;
    private ButtonWidget youtubeNextButton;
    private ButtonWidget youtubeShuffleButton;
    private TextWidget youtubePlaylistStatusText;

    private TextFieldWidget serverSourceNameField;
    private TextWidget serverStatusText;
    private ButtonWidget serverPrevButton;
    private ButtonWidget serverNextButton;
    private ButtonWidget serverShuffleButton;
    private TextWidget serverPlaylistStatusText;

    private boolean dirty;
    private boolean commitOnClose = true;
    private ButtonWidget doneButton;

    public DisplayBlockScreen(DisplayBlockEntity display) {
        super(ScreenTexts.EMPTY);
        this.display = display;
        this.fixedScaleOffset = display instanceof TVBlockEntity || display instanceof BigTVBlockEntity;
    }

    @Override
    protected void init() {
        // Check if this display is locked to creative players only
        if (this.display.requiresOp() && (this.client == null || this.client.player == null || !this.client.player.isCreative())) {
            this.close();
            return;
        }

        int xHalf = this.width / 2;
        int yTop = 60;

        if (this.height < 320) {
            yTop = 35;
        }

        TextWidget confText = new TextWidget(this.width, 0, CONF_TEXT, this.textRenderer);
        confText.setPosition(0, 20);
        confText.setTextColor(0xFFFFFF);
        this.addDrawableChild(confText);

        // Size section
        TextWidget widthText = new TextWidget(WIDTH_TEXT, this.textRenderer);
        widthText.setPosition(xHalf - 154, yTop + 1);
        widthText.setTextColor(0xA0A0A0);
        widthText.alignLeft();
        this.addDrawableChild(widthText);

        TextWidget heightText = new TextWidget(HEIGHT_TEXT, this.textRenderer);
        heightText.setPosition(xHalf - 96, yTop + 1);
        heightText.setTextColor(0xA0A0A0);
        heightText.alignLeft();
        this.addDrawableChild(heightText);

        String widthVal = widthField == null ? Float.toString(this.display.getWidth()) : widthField.getText();
        widthField = new TextFieldWidget(this.textRenderer, xHalf - 154, yTop + 11, 50, 18, Text.empty());
        widthField.setText(widthVal);
        widthField.setEditable(!this.fixedScaleOffset);
        widthField.setChangedListener(val -> this.dirty = true);
        this.addDrawableChild(widthField);

        String heightVal = heightField == null ? Float.toString(this.display.getHeight()) : heightField.getText();
        heightField = new TextFieldWidget(this.textRenderer, xHalf - 96, yTop + 11, 50, 18, Text.empty());
        heightField.setText(heightVal);
        heightField.setEditable(!this.fixedScaleOffset);
        heightField.setChangedListener(val -> this.dirty = true);
        this.addDrawableChild(heightField);

        // Offset section
        TextWidget offsetXText = new TextWidget(OFFSET_X_TEXT, this.textRenderer);
        offsetXText.setPosition(xHalf - 38, yTop + 1);
        offsetXText.setTextColor(0xA0A0A0);
        offsetXText.alignLeft();
        this.addDrawableChild(offsetXText);

        TextWidget offsetYText = new TextWidget(OFFSET_Y_TEXT, this.textRenderer);
        offsetYText.setPosition(xHalf + 20, yTop + 1);
        offsetYText.setTextColor(0xA0A0A0);
        offsetYText.alignLeft();
        this.addDrawableChild(offsetYText);

        TextWidget offsetZText = new TextWidget(OFFSET_Z_TEXT, this.textRenderer);
        offsetZText.setPosition(xHalf + 78, yTop + 1);
        offsetZText.setTextColor(0xA0A0A0);
        offsetZText.alignLeft();
        this.addDrawableChild(offsetZText);

        String offsetXVal = offsetXField == null ? Double.toString(this.display.getOffsetX()) : offsetXField.getText();
        offsetXField = new TextFieldWidget(this.textRenderer, xHalf - 38, yTop + 11, 50, 18, Text.empty());
        offsetXField.setText(offsetXVal);
        offsetXField.setEditable(!this.fixedScaleOffset);
        offsetXField.setChangedListener(val -> this.dirty = true);
        this.addDrawableChild(offsetXField);

        String offsetYVal = offsetYField == null ? Double.toString(this.display.getOffsetY()) : offsetYField.getText();
        offsetYField = new TextFieldWidget(this.textRenderer, xHalf + 20, yTop + 11, 50, 18, Text.empty());
        offsetYField.setText(offsetYVal);
        offsetYField.setEditable(!this.fixedScaleOffset);
        offsetYField.setChangedListener(val -> this.dirty = true);
        this.addDrawableChild(offsetYField);

        String offsetZVal = offsetZField == null ? Double.toString(this.display.getOffsetZ()) : offsetZField.getText();
        offsetZField = new TextFieldWidget(this.textRenderer, xHalf + 78, yTop + 11, 50, 18, Text.empty());
        offsetZField.setText(offsetZVal);
        offsetZField.setEditable(!this.fixedScaleOffset);
        offsetZField.setChangedListener(val -> this.dirty = true);
            this.addDrawableChild(offsetZField);

            // Rotation section — only for WebDisplay and WebDisplayP (not TV/BigTV)
            int rotationRowHeight = 0;
            if (!this.fixedScaleOffset) {
                rotationRowHeight = 30;

                TextWidget rotXText = new TextWidget(ROTATION_X_TEXT, this.textRenderer);
                rotXText.setPosition(xHalf - 154, yTop + 31);
                rotXText.setTextColor(0xA0A0A0);
                rotXText.alignLeft();
                this.addDrawableChild(rotXText);

                TextWidget rotYText = new TextWidget(ROTATION_Y_TEXT, this.textRenderer);
                rotYText.setPosition(xHalf - 38, yTop + 31);
                rotYText.setTextColor(0xA0A0A0);
                rotYText.alignLeft();
                this.addDrawableChild(rotYText);

                TextWidget rotZText = new TextWidget(ROTATION_Z_TEXT, this.textRenderer);
                rotZText.setPosition(xHalf + 78, yTop + 31);
                rotZText.setTextColor(0xA0A0A0);
                rotZText.alignLeft();
                this.addDrawableChild(rotZText);

                float rotXVal = rotationXSlider == null ? this.display.getRotationX() : rotationXSlider.getRotation();
                float rotYVal = rotationYSlider == null ? this.display.getRotationY() : rotationYSlider.getRotation();
                float rotZVal = rotationZSlider == null ? this.display.getRotationZ() : rotationZSlider.getRotation();

                rotationXSlider = new RotationSliderWidget(xHalf - 154, yTop + 41, 100, 20, rotXVal);
                rotationXSlider.setChangedListener(val -> this.dirty = true);
                this.addDrawableChild(rotationXSlider);

                rotationYSlider = new RotationSliderWidget(xHalf - 38, yTop + 41, 100, 20, rotYVal);
                rotationYSlider.setChangedListener(val -> this.dirty = true);
                this.addDrawableChild(rotationYSlider);

                rotationZSlider = new RotationSliderWidget(xHalf + 78, yTop + 41, 100, 20, rotZVal);
                rotationZSlider.setChangedListener(val -> this.dirty = true);
                this.addDrawableChild(rotationZSlider);

                if (this.displaySide == null) {
                    this.displaySide = this.display.getDisplaySide();
                }
                displaySideButton = ButtonWidget.builder(this.getDisplaySideMessage(), button -> {
                    DisplayBlockEntity.DisplaySide[] values = DisplayBlockEntity.DisplaySide.values();
                    this.displaySide = values[(this.displaySide.ordinal() + 1) % values.length];
                    button.setMessage(this.getDisplaySideMessage());
                    this.dirty = true;
                }).dimensions(xHalf + 186, yTop + 41, 76, 20).build();
                this.addDrawableChild(displaySideButton);
            }

            DisplaySource source = this.display.getSource();
        if (this.sourceType == null) {
            this.sourceType = SourceType.YOUTUBE;
            if (source instanceof TwitchDisplaySource) {
                this.sourceType = SourceType.TWITCH;
            } else if (source instanceof RawDisplaySource rawSource && rawSource.getUri() != null) {
                this.sourceType = SourceType.RAW;
            } else if (source instanceof ServerDisplaySource) {
                this.sourceType = SourceType.SERVER;
            }
        }

        sourceTypeButton = ButtonWidget.builder(this.sourceType.getText(), button -> {
            SourceType[] values = SourceType.values();
            this.sourceType = values[(this.sourceType.ordinal() + 1) % values.length];
            button.setMessage(this.sourceType.getText());
            if (this.client != null) {
                this.init(this.client, this.width, this.height);
            }
        }).dimensions(xHalf + 136, yTop + 10, 76, 20).build();
        this.addDrawableChild(sourceTypeButton);

        boolean isBaseDisplay = this.display.getCachedState().getBlock() instanceof DisplayBlock && !(this.display.getCachedState().getBlock() instanceof WebDisplayPBlock)&& !(this.display.getCachedState().getBlock() instanceof TVBlock)&& !(this.display.getCachedState().getBlock() instanceof BigTVBlock);
        float maxRenderDistance = isBaseDisplay ? 512f : 64f;

        float renderDistanceVal = renderDistanceSlider == null ? this.display.getRenderDistance() : renderDistanceSlider.getDistance();
        int audioRowY = yTop + 36 + rotationRowHeight;
        renderDistanceSlider = new AudioDistanceSliderWidget(xHalf - 154, audioRowY, 150, 20, renderDistanceVal, maxRenderDistance, RENDER_DISTANCE_TEXT_KEY);
        renderDistanceSlider.setChangedListener(val -> {
            if (audioDistanceSlider != null) {
                audioDistanceSlider.setMaxDistance(val);
            }
            this.dirty = true;
        });
        this.addDrawableChild(renderDistanceSlider);

        float audioDistanceVal = audioDistanceSlider == null ? this.display.getAudioDistance() : audioDistanceSlider.getDistance();
        audioDistanceSlider = new AudioDistanceSliderWidget(xHalf + 4, audioRowY, 150, 20, audioDistanceVal, renderDistanceVal, AUDIO_DISTANCE_TEXT_KEY);
        audioDistanceSlider.setChangedListener(val -> this.dirty = true);
        this.addDrawableChild(audioDistanceSlider);

        float audioVolumeVal = audioVolumeSlider == null ? this.display.getAudioVolume() : audioVolumeSlider.getVolume();
        int audioVolumeRowY = audioRowY + 24;
        audioVolumeSlider = new AudioVolumeSliderWidget(xHalf - 154, audioVolumeRowY, 150, 20, audioVolumeVal);
        audioVolumeSlider.setChangedListener(val -> this.dirty = true);
        this.addDrawableChild(audioVolumeSlider);

        float curvatureVal = curvatureSlider == null ? this.display.getCurvature() : curvatureSlider.getCurvature();
        curvatureSlider = new CurvatureSliderWidget(xHalf + 4, audioVolumeRowY, 73, 20, curvatureVal);
        curvatureSlider.setChangedListener(val -> this.dirty = true);
        this.addDrawableChild(curvatureSlider);

        float brightnessVal = brightnessSlider == null ? this.display.getBrightness() : brightnessSlider.getBrightness();
        brightnessSlider = new BrightnessSliderWidget(xHalf + 81, audioVolumeRowY, 73, 20, brightnessVal);
        brightnessSlider.setChangedListener(val -> this.dirty = true);
        this.addDrawableChild(brightnessSlider);

        int ySourceTop = yTop + 60 + rotationRowHeight + 24;
        int ySourceBottom = ySourceTop;

        if (sourceType == SourceType.RAW) {

            TextWidget uriText = new TextWidget(URL_TEXT, this.textRenderer);
            uriText.setPosition(xHalf - 154, ySourceTop);
            uriText.setTextColor(0xA0A0A0);
            uriText.alignLeft();
            this.addDrawableChild(uriText);

            String rawUriVal = "";
            if (rawUriField != null) {
                rawUriVal = rawUriField.getText();
            } else if (source instanceof RawDisplaySource rawSource) {
                if (rawSource.getUri() != null) {
                    rawUriVal = rawSource.getUri().toString();
                }
            }
            rawUriField = new TextFieldWidget(this.textRenderer, xHalf - 154, ySourceTop + 10, 308, 20, Text.empty());
            rawUriField.setMaxLength(32000);
            rawUriField.setText(rawUriVal);
            rawUriField.setChangedListener(val -> this.dirty = true);
            this.addDrawableChild(rawUriField);

            boolean initialRawRandomStart = source instanceof RawDisplaySource rawSrc && rawSrc.isRandomStartFrame();
            ButtonWidget rawRandomStartButton = ButtonWidget.builder(
                    Text.literal(initialRawRandomStart ? "Random Start: On" : "Random Start: Off"),
                    button -> this.onRawRandomStartFrame())
                    .dimensions(xHalf - 154, ySourceTop + 36, 150, 20)
                    .build();
            this.addDrawableChild(rawRandomStartButton);

            ySourceBottom += 10 + 40 + 24;

        } else if (sourceType == SourceType.TWITCH) {

            TextWidget channelText = new TextWidget(CHANNEL_TEXT, this.textRenderer);
            channelText.setPosition(xHalf - 154, ySourceTop);
            channelText.setTextColor(0xA0A0A0);
            channelText.alignLeft();
            this.addDrawableChild(channelText);

            String twitchChannelVal = "";
            if (twitchChannelField != null) {
                twitchChannelVal = twitchChannelField.getText();
            } else if (source instanceof TwitchDisplaySource twitchSource) {
                twitchChannelVal = twitchSource.getChannel();
                this.requestTwitchPlaylist(twitchChannelVal);
            } else {
                this.requestTwitchPlaylist("");
            }

            twitchChannelField = new TextFieldWidget(this.textRenderer, xHalf - 154, ySourceTop + 10, 308, 20, Text.empty());
            twitchChannelField.setMaxLength(64);
            twitchChannelField.setText(twitchChannelVal);
            twitchChannelField.setChangedListener(val -> {
                this.requestTwitchPlaylist(val);
                this.dirty = true;
            });
            this.addDrawableChild(this.twitchChannelField);

            twitchQualityText = new TextWidget(QUALITY_TEXT, this.textRenderer);
            twitchQualityText.setPosition(xHalf - 154, ySourceTop + 40);
            twitchQualityText.setTextColor(0xA0A0A0);
            twitchQualityText.alignLeft();
            this.addDrawableChild(twitchQualityText);

            twitchQualitySlider = new QualitySliderWidget(xHalf - 154, ySourceTop + 50, 308, 20, twitchQualitySlider);
            twitchQualitySlider.setChangedListener(val -> this.dirty = true);
            this.addDrawableChild(twitchQualitySlider);

            ySourceBottom += 50 + 40;

        } else if (sourceType == SourceType.YOUTUBE) {

            TextWidget videoIdText = new TextWidget(VIDEO_ID_TEXT, this.textRenderer);
            videoIdText.setPosition(xHalf - 154, ySourceTop);
            videoIdText.setTextColor(0xA0A0A0);
            videoIdText.alignLeft();
            this.addDrawableChild(videoIdText);

            String youtubeVideoIdVal = "";
            if (youtubeVideoIdField != null) {
                youtubeVideoIdVal = youtubeVideoIdField.getText();
            } else if (source instanceof YoutubeDisplaySource youtubeSource) {
                if (youtubeSource.hasPlaylist()) {
                    youtubeVideoIdVal = youtubeSource.getSourceText();
                } else {
                    youtubeVideoIdVal = youtubeSource.getVideoId();
                }
                List<String> ids = parseYoutubeVideoIds(youtubeVideoIdVal);
                this.asyncYoutubePlaylist.push(ids.isEmpty() ? "" : ids.get(0));
            } else {
                this.asyncYoutubePlaylist.push("");
            }

            youtubeVideoIdField = new TextFieldWidget(this.textRenderer, xHalf - 154, ySourceTop + 10, 308, 20, Text.empty());
            youtubeVideoIdField.setMaxLength(1024);
            youtubeVideoIdField.setText(youtubeVideoIdVal);
            youtubeVideoIdField.setChangedListener(val -> {
                List<String> ids = parseYoutubeVideoIds(val);
                this.asyncYoutubePlaylist.push(ids.isEmpty() ? "" : ids.get(0));
                this.dirty = true;
            });

            this.addDrawableChild(this.youtubeVideoIdField);

            youtubeQualityText = new TextWidget(QUALITY_TEXT, this.textRenderer);
            youtubeQualityText.setPosition(xHalf - 154, ySourceTop + 40);
            youtubeQualityText.setTextColor(0xA0A0A0);
            youtubeQualityText.alignLeft();
            this.addDrawableChild(youtubeQualityText);

            youtubeQualitySlider = new QualitySliderWidget(xHalf - 154, ySourceTop + 50, 308, 20, youtubeQualitySlider);
            youtubeQualitySlider.setChangedListener(val -> this.dirty = true);
            this.addDrawableChild(youtubeQualitySlider);

            youtubePrevButton = ButtonWidget.builder(Text.literal("Prev"), button -> this.onYoutubePlaylistPrevious())
                    .dimensions(xHalf + 4, ySourceTop + 95, 75, 20)
                    .build();
            youtubeNextButton = ButtonWidget.builder(Text.literal("Next"), button -> this.onYoutubePlaylistNext())
                    .dimensions(xHalf + 83, ySourceTop + 95, 75, 20)
                    .build();
            this.addDrawableChild(youtubePrevButton);
            this.addDrawableChild(youtubeNextButton);

            boolean initialShuffle = source instanceof YoutubeDisplaySource ytSrc && ytSrc.isShuffle();
            youtubeShuffleButton = ButtonWidget.builder(
                    Text.literal(initialShuffle ? "Shuffle: On" : "Shuffle: Off"),
                    button -> this.onYoutubePlaylistShuffle())
                    .dimensions(xHalf - 154, ySourceTop + 95, 75, 20)
                    .build();
            this.addDrawableChild(youtubeShuffleButton);

            youtubePlaylistStatusText = new TextWidget(this.width, 0, Text.empty(), this.textRenderer);
            youtubePlaylistStatusText.setPosition(xHalf + 4, ySourceTop + 120);
            youtubePlaylistStatusText.setTextColor(0xA0A0A0);
            youtubePlaylistStatusText.alignLeft();
            youtubePlaylistStatusText.visible = false;
            this.addDrawableChild(youtubePlaylistStatusText);

            updateYoutubePlaylistControls(source instanceof YoutubeDisplaySource youtubeSource ? youtubeSource : null);
            ySourceBottom += 95 + 40;

        } else if (sourceType == SourceType.SERVER) {

            TextWidget serverNameLabel = new TextWidget(SERVER_SOURCE_NAME_TEXT, this.textRenderer);
            serverNameLabel.setPosition(xHalf - 154, ySourceTop);
            serverNameLabel.setTextColor(0xA0A0A0);
            serverNameLabel.alignLeft();
            this.addDrawableChild(serverNameLabel);

            String serverNameVal = "";
            if (serverSourceNameField != null) {
                serverNameVal = serverSourceNameField.getText();
            } else if (source instanceof ServerDisplaySource serverSource) {
                serverNameVal = serverSource.getSourceName();
            }
            serverSourceNameField = new TextFieldWidget(this.textRenderer, xHalf - 154, ySourceTop + 10, 308, 20, Text.empty());
            serverSourceNameField.setMaxLength(128);
            serverSourceNameField.setText(serverNameVal);
            serverSourceNameField.setChangedListener(val -> this.dirty = true);
            this.addDrawableChild(serverSourceNameField);

            serverStatusText = new TextWidget(this.width, 0, Text.empty(), this.textRenderer);
            serverStatusText.setPosition(xHalf - 154, ySourceTop + 36);
            serverStatusText.setTextColor(0xA0A0A0);
            serverStatusText.alignLeft();
            // Show current resolved status. A non-empty broadcast list is
            // not enough: scheme-less entries (bare filenames from older
            // servers) look "resolved" here but cannot be played, which is
            // exactly how displays ended up black with URI null. Distinguish
            // waiting-for-broadcast / not-on-server / empty / scheme-less.
            if (!serverNameVal.isEmpty()) {
                List<String> resolved = DisplayNetworking.resolveServerSource(serverNameVal);
                String usableUrl = null;
                String firstEntry = null;
                if (resolved != null && !resolved.isEmpty()) {
                    firstEntry = resolved.get(0);
                    for (String entry : resolved) {
                        try {
                            if (entry != null && URI.create(entry).getScheme() != null) {
                                usableUrl = entry;
                                break;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
                if (usableUrl != null) {
                    String text = resolved.size() == 1
                            ? "Resolved: " + usableUrl
                            : "Resolved: " + usableUrl + " (+" + (resolved.size() - 1) + " more)";
                    serverStatusText.setMessage(Text.literal(text));
                    serverStatusText.setTextColor(0x55FF55);
                } else if (firstEntry != null) {
                    serverStatusText.setMessage(Text.literal("Local file '" + firstEntry + "' has no server URL (reload server)"));
                    serverStatusText.setTextColor(0xFFAA55);
                } else if (!DisplayNetworking.hasReceivedServerSourcesCache()) {
                    serverStatusText.setMessage(Text.literal("Waiting for server sources broadcast..."));
                    serverStatusText.setTextColor(0xA0A0A0);
                } else if (DisplayNetworking.hasServerSourceName(serverNameVal)) {
                    serverStatusText.setMessage(Text.literal("On server, but no playable URLs (HTTP server down?)"));
                    serverStatusText.setTextColor(0xFFAA55);
                } else {
                    serverStatusText.setMessage(Text.literal("Not found on server (check sources.txt name)"));
                    serverStatusText.setTextColor(0xFF6052);
                }
            }
            this.addDrawableChild(serverStatusText);

            // Playlist controls — same layout as the YouTube tab
            serverPrevButton = ButtonWidget.builder(Text.literal("Prev"), button -> this.onServerPlaylistPrevious())
                    .dimensions(xHalf + 4, ySourceTop + 55, 75, 20)
                    .build();
            serverNextButton = ButtonWidget.builder(Text.literal("Next"), button -> this.onServerPlaylistNext())
                    .dimensions(xHalf + 83, ySourceTop + 55, 75, 20)
                    .build();
            this.addDrawableChild(serverPrevButton);
            this.addDrawableChild(serverNextButton);

            boolean initialServerShuffle = !(source instanceof ServerDisplaySource srvSrc) || srvSrc.isShuffle();
            serverShuffleButton = ButtonWidget.builder(
                    Text.literal(initialServerShuffle ? "Shuffle: On" : "Shuffle: Off"),
                    button -> this.onServerPlaylistShuffle())
                    .dimensions(xHalf + 162, ySourceTop + 55, 75, 20)
                    .build();
            this.addDrawableChild(serverShuffleButton);

            boolean initialServerRandomStart = !(source instanceof ServerDisplaySource srvSrc2) || srvSrc2.isRandomStartFrame();
            ButtonWidget serverRandomStartButton = ButtonWidget.builder(
                    Text.literal(initialServerRandomStart ? "Random Start: On" : "Random Start: Off"),
                    button -> this.onServerRandomStartFrame())
                    .dimensions(xHalf - 154, ySourceTop + 55, 75, 20)
                    .build();
            this.addDrawableChild(serverRandomStartButton);

            serverPlaylistStatusText = new TextWidget(this.width, 0, Text.empty(), this.textRenderer);
            serverPlaylistStatusText.setPosition(xHalf - 154, ySourceTop + 80);
            serverPlaylistStatusText.setTextColor(0xA0A0A0);
            serverPlaylistStatusText.alignLeft();
            serverPlaylistStatusText.visible = false;
            this.addDrawableChild(serverPlaylistStatusText);

            updateServerPlaylistControls(source instanceof ServerDisplaySource srvSrc ? srvSrc : null);

            ySourceBottom += 80 + 20;

        }

        errorText = new TextWidget(this.width, 0, Text.empty(), this.textRenderer);
        errorText.setPosition(0, ySourceBottom);
        errorText.setTextColor(0xFF6052);
        errorText.visible = false;
        this.addDrawableChild(errorText);

        int yButtonTop = Math.min(Math.max(height / 4 + 120 + 12, ySourceBottom + 20), this.height - 25);

        // Lock button to toggle creative-only access (only for creative mode players)
        boolean isCreativePlayer = this.client != null && this.client.player != null && this.client.player.isCreative();
        if (isCreativePlayer) {
            ButtonWidget lockButton = ButtonWidget.builder(Text.literal(this.display.requiresOp() ? "Creative Only: On" : "Creative Only: Off"), button -> {
                this.display.setRequiresOp(!this.display.requiresOp());
                button.setMessage(Text.literal(this.display.requiresOp() ? "Creative Only: On" : "Creative Only: Off"));
                this.dirty = true;
            }).dimensions(xHalf - 4 - 150, yButtonTop - 30, 150, 20).build();
            this.addDrawableChild(lockButton);
        }

        doneButton = ButtonWidget.builder(ScreenTexts.DONE, button -> this.commitAndClose())
                .dimensions(xHalf - 4 - 150, yButtonTop, 150, 20)
                .build();
        doneButton.active = false;
        this.addDrawableChild(doneButton);

        ButtonWidget cancelButton = ButtonWidget.builder(ScreenTexts.CANCEL, button -> this.cancelAndClose())
                .dimensions(xHalf + 4, yButtonTop, 150, 20)
                .build();
        this.addDrawableChild(cancelButton);

        this.dirty = true;

    }

    /**
     * Initiate a Twitch playlist fetch (async). The result is polled in {@link #tick()}.
     */
    private void requestTwitchPlaylist(String channel) {
        this.pendingTwitchChannel = channel;
        this.twitchPlaylist = null;
        this.twitchPlaylistExc = null;
        if (channel != null && !channel.isEmpty()) {
            this.twitchFuture = WebStreamerClientMod.TWITCH_CLIENT.requestPlaylist(channel);
        } else {
            this.twitchFuture = null;
        }
    }

    /**
     * Show that the current configuration is valid and the "done" button can be pressed.
     */
    private void showValid() {
        this.doneButton.active = true;
        this.errorText.visible = false;
    }

    /**
     * Show that the current configuration contains an error and the "done" button cannot be pressed.
     * @param message The message for the error.
     */
    private void showError(Text message) {
        this.doneButton.active = false;
        this.errorText.setMessage(message);
        this.errorText.visible = true;
    }

    private void updateYoutubePlaylistControls(YoutubeDisplaySource youtubeSource) {
        boolean playlist = youtubeSource != null && youtubeSource.hasPlaylist();
        if (this.youtubePlaylistStatusText != null) {
            if (playlist) {
                this.youtubePlaylistStatusText.setMessage(Text.literal(
                        String.format("Playlist %d/%d", youtubeSource.getPlaylistIndex() + 1, youtubeSource.getPlaylistSize())));
            } else {
                this.youtubePlaylistStatusText.setMessage(Text.empty());
            }
            this.youtubePlaylistStatusText.visible = playlist;
        }
        if (this.youtubePrevButton != null) {
            this.youtubePrevButton.visible = playlist;
            this.youtubePrevButton.active = playlist;
        }
        if (this.youtubeNextButton != null) {
            this.youtubeNextButton.visible = playlist;
            this.youtubeNextButton.active = playlist;
        }
        if (this.youtubeShuffleButton != null) {
            boolean shuffleOn = youtubeSource != null && youtubeSource.isShuffle();
            this.youtubeShuffleButton.setMessage(Text.literal(shuffleOn ? "Shuffle: On" : "Shuffle: Off"));
            this.youtubeShuffleButton.visible = playlist;
            this.youtubeShuffleButton.active = playlist;
        }
    }

    private void onYoutubePlaylistPrevious() {
        DisplaySource source = this.display.getSource();
        if (source instanceof YoutubeDisplaySource youtubeSource && youtubeSource.previousVideo()) {
            this.display.setSource(youtubeSource);
            DisplayNetworking.sendDisplayUpdate(this.display);
            updateYoutubePlaylistControls(youtubeSource);
            this.dirty = true;
        }
    }

    private void onYoutubePlaylistNext() {
        DisplaySource source = this.display.getSource();
        if (source instanceof YoutubeDisplaySource youtubeSource && youtubeSource.advanceVideo()) {
            this.display.setSource(youtubeSource);
            DisplayNetworking.sendDisplayUpdate(this.display);
            updateYoutubePlaylistControls(youtubeSource);
            this.dirty = true;
        }
    }

    private void onYoutubePlaylistShuffle() {
        DisplaySource source = this.display.getSource();
        if (source instanceof YoutubeDisplaySource youtubeSource) {
            youtubeSource.setShuffle(!youtubeSource.isShuffle());
            this.display.setSource(youtubeSource);
            DisplayNetworking.sendDisplayUpdate(this.display);
            updateYoutubePlaylistControls(youtubeSource);
            this.dirty = true;
        }
    }

    private void updateServerPlaylistControls(ServerDisplaySource serverSource) {
        boolean playlist = serverSource != null && serverSource.hasPlaylist();
        if (this.serverPlaylistStatusText != null) {
            if (playlist) {
                this.serverPlaylistStatusText.setMessage(Text.literal(
                        String.format("Playlist %d/%d", serverSource.getPlaylistIndex() + 1, serverSource.getPlaylistSize())));
            } else {
                this.serverPlaylistStatusText.setMessage(Text.empty());
            }
            this.serverPlaylistStatusText.visible = playlist;
        }
        if (this.serverPrevButton != null) {
            this.serverPrevButton.visible = playlist;
            this.serverPrevButton.active = playlist;
        }
        if (this.serverNextButton != null) {
            this.serverNextButton.visible = playlist;
            this.serverNextButton.active = playlist;
        }
        if (this.serverShuffleButton != null) {
            boolean shuffleOn = serverSource == null || serverSource.isShuffle();
            this.serverShuffleButton.setMessage(Text.literal(shuffleOn ? "Shuffle: On" : "Shuffle: Off"));
        }
    }

    private void onServerPlaylistPrevious() {
        DisplaySource source = this.display.getSource();
        if (source instanceof ServerDisplaySource serverSource && serverSource.previousVideo()) {
            this.display.setSource(serverSource);
            DisplayNetworking.sendDisplayUpdate(this.display);
            updateServerPlaylistControls(serverSource);
            this.dirty = true;
        }
    }

    private void onServerPlaylistNext() {
        DisplaySource source = this.display.getSource();
        if (source instanceof ServerDisplaySource serverSource && serverSource.advanceVideo()) {
            this.display.setSource(serverSource);
            DisplayNetworking.sendDisplayUpdate(this.display);
            updateServerPlaylistControls(serverSource);
            this.dirty = true;
        }
    }

    private void onServerPlaylistShuffle() {
        DisplaySource source = this.display.getSource();
        if (source instanceof ServerDisplaySource serverSource) {
            serverSource.setShuffle(!serverSource.isShuffle());
            this.display.setSource(serverSource);
            DisplayNetworking.sendDisplayUpdate(this.display);
            updateServerPlaylistControls(serverSource);
            this.dirty = true;
        }
    }

    private void onRawRandomStartFrame() {
        DisplaySource source = this.display.getSource();
        if (source instanceof RawDisplaySource rawSource) {
            rawSource.setRandomStartFrame(!rawSource.isRandomStartFrame());
            this.display.setSource(rawSource);
            DisplayNetworking.sendDisplayUpdate(this.display);
            this.dirty = true;
            // Re-init to update button text
            if (this.client != null) {
                this.init(this.client, this.width, this.height);
            }
        }
    }

    private void onServerRandomStartFrame() {
        DisplaySource source = this.display.getSource();
        if (source instanceof ServerDisplaySource serverSource) {
            serverSource.setRandomStartFrame(!serverSource.isRandomStartFrame());
            this.display.setSource(serverSource);
            DisplayNetworking.sendDisplayUpdate(this.display);
            this.dirty = true;
            if (this.client != null) {
                this.init(this.client, this.width, this.height);
            }
        }
    }

    private Text getDisplaySideMessage() {
        return Text.translatable(VISIBLE_SIDE_TEXT_KEY + "." + this.displaySide.name().toLowerCase());
    }

    /**
     * Internal function to refresh the state of the "done" button, to activate it only if inputs are valid.
     * @param commit Set to true in order to commit these changes to the display block entity and send an update.
     * @return True if the configuration is valid and, if requested, has been committed.
     */
    private boolean refresh(boolean commit) {

        float width, height;
        double offsetX, offsetY, offsetZ;

        if (this.fixedScaleOffset) {
            width = this.display.getWidth();
            height = this.display.getHeight();
            offsetX = this.display.getOffsetX();
            offsetY = this.display.getOffsetY();
            offsetZ = this.display.getOffsetZ();
        } else {
            try {
                width = Float.parseFloat(this.widthField.getText());
                height = Float.parseFloat(this.heightField.getText());
            } catch (NumberFormatException e) {
                this.showError(ERR_INVALID_SIZE);
                return false;
            }

            try {
                offsetX = Double.parseDouble(this.offsetXField.getText());
                offsetY = Double.parseDouble(this.offsetYField.getText());
                offsetZ = Double.parseDouble(this.offsetZField.getText());
            } catch (NumberFormatException e) {
                this.showError(ERR_INVALID_OFFSET);
                return false;
            }
        }

        URI rawUri = null;
        String twitchChannel = null;
        String twitchQuality = null;
        String youtubeVideoId = null;
        String youtubeQuality = null;

        SourceType sourceType = this.sourceType;

        if (sourceType == SourceType.RAW) {

            String rawUriVal = this.rawUriField.getText();
            if (!rawUriVal.isEmpty()) {
                try {
                    rawUri = new URI(rawUriVal);
                } catch (URISyntaxException e) {
                    this.showError(Text.literal(e.getMessage()));
                    return false;
                }
            }

        } else if (sourceType == SourceType.TWITCH) {

            // Check if a Twitch fetch is still pending
            if (this.twitchFuture != null && !this.twitchFuture.isDone()) {
                this.showError(ERR_PENDING);
                return false;
            } else if (this.twitchPlaylistExc != null) {
                this.showError(switch (this.twitchPlaylistExc.getExceptionType()) {
                    case UNKNOWN -> ERR_TWITCH;
                    case NO_TOKEN -> ERR_NO_TOKEN_TEXT;
                    case CHANNEL_NOT_FOUND -> ERR_CHANNEL_NOT_FOUND_TEXT;
                    case CHANNEL_OFFLINE -> ERR_CHANNEL_OFFLINE_TEXT;
                });
                return false;
            } else if (this.twitchPlaylist == null) {
                this.showError(Text.empty());
                return false;
            }

            this.twitchQualitySlider.visible = true;
            this.twitchQualityText.visible = true;

            PlaylistQuality twitchQualityRaw = this.twitchQualitySlider.getQuality();
            if (twitchQualityRaw == null) {
                throw new IllegalStateException("twitch quality should be present if playlist is present");
            }

            twitchChannel = this.twitchPlaylist.getChannel();
            twitchQuality = twitchQualityRaw.name();

        } else if (sourceType == SourceType.YOUTUBE) {

            if (this.asyncYoutubePlaylist.requested() || !this.asyncYoutubePlaylist.idle()) {
                this.showError(ERR_PENDING);
                return false;
            } else if (this.youtubePlaylistExc != null) {
                this.showError(switch (this.youtubePlaylistExc.getExceptionType()) {
                    case FETCH_FAILED, PARSE_FAILED -> ERR_YOUTUBE;
                    case INVALID_VIDEO_ID, VIDEO_NOT_FOUND -> ERR_YOUTUBE_NOT_FOUND_TEXT;
                    case VIDEO_UNAVAILABLE -> ERR_YOUTUBE_UNAVAILABLE_TEXT;
                    case NO_STREAMS -> ERR_YOUTUBE_NO_STREAMS_TEXT;
                });
                return false;
            } else if (this.youtubePlaylist == null) {
                this.showError(Text.empty());
                return false;
            }

            this.youtubeQualitySlider.visible = true;
            this.youtubeQualityText.visible = true;

            PlaylistQuality youtubeQualityRaw = this.youtubeQualitySlider.getQuality();
            if (youtubeQualityRaw == null) {
                throw new IllegalStateException("youtube quality should be present if playlist is present");
            }

            youtubeQuality = youtubeQualityRaw.name();
            youtubeVideoId = this.youtubeVideoIdField != null ? this.youtubeVideoIdField.getText() : this.youtubePlaylist.getChannel();

        } else if (sourceType == SourceType.SERVER) {

            String serverName = this.serverSourceNameField != null ? this.serverSourceNameField.getText() : "";
            if (serverName.isBlank()) {
                this.showError(ERR_SERVER_NOT_FOUND_TEXT);
                return false;
            }
            // Once a broadcast has been received, a missing name is a
            // definite config error (typo/case or not yet added on the
            // server) — fail here instead of saving a permanently black
            // display that only retries resolution forever.
            if (DisplayNetworking.hasReceivedServerSourcesCache()
                    && !DisplayNetworking.hasServerSourceName(serverName)) {
                this.showError(ERR_SERVER_NOT_FOUND_TEXT);
                return false;
            }

        }

        this.showValid();

        if (commit) {

            if (!this.fixedScaleOffset) {
                if (this.display.getCachedState().getBlock() instanceof WebDisplayPBlock) {
                    width = Math.min(width, WebDisplayPBlock.MAX_SIZE);
                    height = Math.min(height, WebDisplayPBlock.MAX_SIZE);
                    offsetX = Math.max(-WebDisplayPBlock.MAX_OFFSET, Math.min(WebDisplayPBlock.MAX_OFFSET, offsetX));
                    offsetY = Math.max(-WebDisplayPBlock.MAX_OFFSET, Math.min(WebDisplayPBlock.MAX_OFFSET, offsetY));
                    offsetZ = Math.max(-WebDisplayPBlock.MAX_OFFSET, Math.min(WebDisplayPBlock.MAX_OFFSET, offsetZ));
                }
                this.display.setSize(width, height);
                this.display.setOffset(offsetX, offsetY, offsetZ);
            }

            float audioDistance = this.audioDistanceSlider.getDistance();
            float audioVolume = this.audioVolumeSlider.getVolume();
            float renderDistance = this.renderDistanceSlider.getDistance();
            audioDistance = Math.min(audioDistance, renderDistance);
            this.display.setRenderDistance(renderDistance);
            this.display.setAudioConfig(audioDistance, audioVolume);

            float rotX = this.fixedScaleOffset ? 0f : this.rotationXSlider.getRotation();
            float rotY = this.fixedScaleOffset ? 0f : this.rotationYSlider.getRotation();
            float rotZ = this.fixedScaleOffset ? 0f : this.rotationZSlider.getRotation();
            this.display.setRotation(rotX, rotY, rotZ);

            float curvature = this.fixedScaleOffset ? 0f : this.curvatureSlider.getCurvature();
            this.display.setCurvature(curvature);

            float brightness = this.brightnessSlider.getBrightness();
            this.display.setBrightness(brightness);

            DisplayBlockEntity.DisplaySide side = this.displaySide == null ? DisplayBlockEntity.DisplaySide.FRONT : this.displaySide;
            if (!this.fixedScaleOffset) {
                this.display.setDisplaySide(side);
            }

            if (sourceType == SourceType.RAW) {
                if (rawUri != null && rawUri.getScheme() == null) {
                    // Local path with no scheme — prefix with local HTTP server
                    String path = rawUri.getPath();
                    if (path == null || path.isEmpty()) path = "/" + rawUri.toString();
                    int httpPort = ServerSourceRegistry.getHttpPort();
                    rawUri = URI.create("http://localhost:" + httpPort + (path.startsWith("/") ? path : "/" + path));
                }
                this.display.setSource(new RawDisplaySource(rawUri));
            } else if (sourceType == SourceType.TWITCH) {
                this.display.setSource(new TwitchDisplaySource(twitchChannel, twitchQuality));
            } else if (sourceType == SourceType.YOUTUBE) {
                String youtubeInput = youtubeVideoId == null ? "" : youtubeVideoId;
                List<String> youtubeIds = parseYoutubeVideoIds(youtubeInput);
                if (youtubeInput.isBlank()) {
                    this.showError(ERR_YOUTUBE);
                    return false;
                }

                if (YoutubeClient.extractPlaylistId(youtubeInput) != null) {
                    try {
                        List<String> playlistIds = WebStreamerClientMod.YOUTUBE_CLIENT.requestPlaylistVideos(youtubeInput);
                        if (!playlistIds.isEmpty()) {
                            youtubeIds = playlistIds;
                        }
                    } catch (YoutubeClient.YoutubeException e) {
                        this.showError(switch (e.getExceptionType()) {
                            case FETCH_FAILED, PARSE_FAILED -> ERR_YOUTUBE;
                            case INVALID_VIDEO_ID, VIDEO_NOT_FOUND -> ERR_YOUTUBE_NOT_FOUND_TEXT;
                            case VIDEO_UNAVAILABLE -> ERR_YOUTUBE_UNAVAILABLE_TEXT;
                            case NO_STREAMS -> ERR_YOUTUBE_NO_STREAMS_TEXT;
                        });
                        return false;
                    }
                }

                if (youtubeIds.isEmpty()) {
                    this.showError(ERR_YOUTUBE);
                    return false;
                }

                if (youtubeIds.size() > 1) {
                    YoutubeDisplaySource newSource = new YoutubeDisplaySource(youtubeIds, youtubeQuality, youtubeInput);
                    if (this.display.getSource() instanceof YoutubeDisplaySource existingYoutubeSource && existingYoutubeSource.hasPlaylist()) {
                        List<String> existingIds = existingYoutubeSource.getVideoIds();
                        if (existingIds.equals(youtubeIds) || youtubeInput.equals(existingYoutubeSource.getSourceText())) {
                            int currentIndex = existingIds.indexOf(existingYoutubeSource.getCurrentVideoId());
                            if (currentIndex >= 0) {
                                newSource.setPlaylistIndex(currentIndex);
                            }
                        }
                        newSource.setShuffle(existingYoutubeSource.isShuffle());
                    }
                    this.display.setSource(newSource);
                } else {
                    this.display.setSource(new YoutubeDisplaySource(youtubeVideoId.isBlank() ? null : youtubeVideoId, youtubeQuality));
                }
            } else if (sourceType == SourceType.SERVER) {
                String serverName = this.serverSourceNameField.getText();
                DisplaySource existingSource = this.display.getSource();
                if (existingSource instanceof ServerDisplaySource existingServerSource
                        && serverName.equals(existingServerSource.getSourceName())) {
                    // Name unchanged — keep the existing source object to preserve
                    // playlist state (index, shuffle) that may have been modified
                    // via Next/Prev/Shuffle buttons while the GUI was open.
                    this.display.setSource(existingServerSource);
                } else {
                    // Name changed or first setup — create a fresh source.
                    this.display.setSource(new ServerDisplaySource(serverName));
                }
            }

            DisplayNetworking.sendDisplayUpdate(this.display);

        }

        return true;

    }

    /**
     * Internal function to commit the current values to the display block and then close the window. Nothing is
     * committed if any value is invalid.
     */
    @Override
    public void removed() {
        if (this.commitOnClose) {
            this.refresh(true);
        }
        super.removed();
    }

    private void commitAndClose() {
        // Verify player is in creative mode before committing changes if locked
        if (this.display.requiresOp() && (this.client == null || this.client.player == null || !this.client.player.isCreative())) {
            this.commitOnClose = false;
            this.close();
            return;
        }
        if (this.refresh(true)) {
            this.commitOnClose = false;
            this.close();
        }
    }

    /**
     * Internal function to cancel configuration and close the screen.
     */
    private void cancelAndClose() {
        this.commitOnClose = false;
        this.close();
    }

    private static List<String> parseYoutubeVideoIds(String input) {
        if (input == null || input.isBlank()) {
            return List.of();
        }
        String[] tokens = input.split("[,;\\s]+");
        List<String> ids = new java.util.ArrayList<>();
        for (String token : tokens) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            // Try to extract a video ID from a full YouTube URL (e.g. watch?v=xxx or youtu.be/xxx).
            String id = YoutubeClient.extractVideoId(trimmed);
            if (id != null && !id.isBlank() && !id.equals(trimmed)) {
                // extractVideoId successfully extracted a different ID from the URL.
                ids.add(id);
                continue;
            }
            // Check if it's a bare playlist ID (PL..., LL..., etc.)
            String playlistId = YoutubeClient.extractPlaylistId(trimmed);
            if (playlistId != null) {
                ids.add(playlistId);
                continue;
            }
            // Last resort: treat as a bare video ID.
            if (id != null && !id.isBlank()) {
                ids.add(id);
            }
        }
        return ids;
    }

    @Override
    public void tick() {

        super.tick();

        SourceType sourceType = this.sourceType;

        if (sourceType == SourceType.TWITCH) {
            // Poll the async Twitch future (non-blocking)
            if (this.twitchFuture != null && this.twitchFuture.isDone()) {
                try {
                    Playlist pl = this.twitchFuture.get();
                    boolean wasSet = this.twitchQualitySlider.getQuality() != null;
                    this.twitchPlaylist = pl;
                    this.twitchPlaylistExc = null;
                    this.twitchQualitySlider.setQualities(pl.getQualities());
                    // If the slider was new and the current source is a twitch one, set its quality.
                    if (!wasSet && this.display.getSource() instanceof TwitchDisplaySource twitchSource) {
                        this.twitchQualitySlider.setQuality(twitchSource.getQuality());
                    }
                    this.dirty = true;
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof TwitchClient.PlaylistException pe) {
                        this.twitchPlaylist = null;
                        this.twitchPlaylistExc = pe;
                    } else {
                        this.twitchPlaylist = null;
                        this.twitchPlaylistExc = new TwitchClient.PlaylistException(TwitchClient.PlaylistExceptionType.UNKNOWN);
                    }
                    this.twitchQualitySlider.setQualities(null);
                    this.dirty = true;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    this.twitchPlaylist = null;
                    this.twitchPlaylistExc = new TwitchClient.PlaylistException(TwitchClient.PlaylistExceptionType.UNKNOWN);
                    this.twitchQualitySlider.setQualities(null);
                    this.dirty = true;
                } finally {
                    this.twitchFuture = null;
                }
            }
        } else if (sourceType == SourceType.YOUTUBE) {
            this.asyncYoutubePlaylist.fetch(this.executor, pl -> {
                boolean wasSet = this.youtubeQualitySlider.getQuality() != null;
                this.youtubePlaylist = pl;
                this.youtubePlaylistExc = null;
                this.youtubeQualitySlider.setQualities(pl.getQualities());
                // If the slider was new and the current source is a youtube one, set its quality.
                if (!wasSet && this.display.getSource() instanceof YoutubeDisplaySource youtubeSource) {
                    this.youtubeQualitySlider.setQuality(youtubeSource.getQuality());
                }
                this.dirty = true;
            }, exc -> {
                this.youtubePlaylist = null;
                this.youtubePlaylistExc = exc;
                this.youtubeQualitySlider.setQualities(null);
                this.dirty = true;
            });
        } else {
            if (this.twitchFuture != null && this.twitchFuture.isDone()) {
                // Consume the twitch future (discard result) to avoid stale references
                try {
                    this.twitchFuture.get();
                } catch (Exception ignored) {
                } finally {
                    this.twitchFuture = null;
                    this.twitchPlaylist = null;
                    this.twitchPlaylistExc = null;
                }
            }
            this.asyncYoutubePlaylist.fetch(this.executor, pl -> {}, exc -> {});
        }

        if (this.dirty) {
            this.refresh(false);
            this.dirty = false;
        }

    }

    /**
     * Internal enumeration for the cycling button between the different menu mode depending on source type.
     */
    private enum SourceType {

        YOUTUBE(SOURCE_TYPE_YOUTUBE_TEXT),
        TWITCH(SOURCE_TYPE_TWITCH_TEXT),
        RAW(SOURCE_TYPE_RAW_TEXT),
        SERVER(SOURCE_TYPE_SERVER_TEXT);

        private final Text text;
        SourceType(Text text) {
            this.text = text;
        }

        public Text getText() {
            return text;
        }

    }

    /**
     * Internal class for specializing the slider widget for playlist quality.
     */
    private static class QualitySliderWidget extends SliderWidget {

        private int qualityIndex = -1;
        private List<PlaylistQuality> qualities;
        private Consumer<PlaylistQuality> changedListener;

        public QualitySliderWidget(int x, int y, int width, int height, QualitySliderWidget previousSlider) {
            super(x, y, width, height, Text.empty(), 0.0);
            if (previousSlider != null && previousSlider.qualities != null) {
                this.setQualities(previousSlider.qualities);
                this.qualityIndex = previousSlider.qualityIndex;
                this.value = (double) this.qualityIndex  / (double) (this.qualities.size() - 1);
                this.updateMessage();
            } else {
                this.setQualities(null);
            }
        }

        public void setQualities(List<PlaylistQuality> qualities) {
            this.qualities = qualities;
            this.applyValue();
            this.updateMessage();
        }

        public void setQuality(String quality) {
            for (int i = 0; i < this.qualities.size(); i++) {
                if (this.qualities.get(i).name().equals(quality)) {
                    this.qualityIndex = i;
                    this.value = (double) this.qualityIndex  / (double) (this.qualities.size() - 1);
                    this.updateMessage();
                    if (this.changedListener != null) {
                        this.changedListener.accept(this.qualities.get(i));
                    }
                    return;
                }
            }
        }

        public PlaylistQuality getQuality() {
            if (this.qualities == null) {
                return null;
            }
            try {
                return this.qualities.get(this.qualityIndex);
            } catch (IndexOutOfBoundsException e) {
                return null;
            }
        }

        public void setChangedListener(Consumer<PlaylistQuality> changedListener) {
            this.changedListener = changedListener;
        }

        @Override
        protected void updateMessage() {
            if (this.qualityIndex < 0) {
                this.setMessage(NO_QUALITY_TEXT);
            } else {
                this.setMessage(Text.literal(this.qualities.get(this.qualityIndex).name()));
            }
        }

        @Override
        protected void applyValue() {
            if (this.qualities == null || this.qualities.isEmpty()) {
                this.value = 0.0;
                this.qualityIndex = -1;
                this.active = false;
                if (this.changedListener != null) {
                    this.changedListener.accept(null);
                }
            } else {
                this.qualityIndex = (int) Math.round(this.value * (this.qualities.size() - 1));
                this.value = (double) this.qualityIndex  / (double) (this.qualities.size() - 1);
                this.active = true;
                if (this.changedListener != null) {
                    this.changedListener.accept(this.qualities.get(this.qualityIndex));
                }
            }
        }

    }

    /**
     * Custom slider widget for audio distance to block entity.
     */
    private static class AudioDistanceSliderWidget extends SliderWidget {

        private float maxDistance;
        private Consumer<Float> changedListener;
        private String labelKey;

        public AudioDistanceSliderWidget(int x, int y, int width, int height, float distance, float maxDistance, String labelKey) {
            super(x, y, width, height, Text.empty(), maxDistance > 0 ? distance / maxDistance : 0);
            this.maxDistance = maxDistance;
            this.labelKey = labelKey;
            this.updateMessage();
        }

        public void setChangedListener(Consumer<Float> changedListener) {
            this.changedListener = changedListener;
        }

        public void setMaxDistance(float newMax) {
            float distance = getDistance();
            this.maxDistance = newMax;
            this.value = newMax > 0 ? Math.min(distance, newMax) / newMax : 0;
            this.updateMessage();
        }

        public float getDistance() {
            return (float) (this.value * this.maxDistance);
        }

        @Override
        protected void updateMessage() {
            this.setMessage(Text.translatable(this.labelKey).append(": ").append(Integer.toString((int) this.getDistance())));
        }

        @Override
        protected void applyValue() {
            this.changedListener.accept(this.getDistance());
        }

    }

    /**
     * Custom slider widget for audio volume from block entity.
     */
    private static class AudioVolumeSliderWidget extends SliderWidget {

        private Consumer<Float> changedListener;

        public AudioVolumeSliderWidget(int x, int y, int width, int height, float value) {
            super(x, y, width, height, Text.empty(), value);
            this.updateMessage();
        }

        public void setChangedListener(Consumer<Float> changedListener) {
            this.changedListener = changedListener;
        }

        public float getVolume() {
            return (float) this.value;
        }

        @Override
        protected void updateMessage() {
            Text text = (this.value == 0.0) ? ScreenTexts.OFF : Text.literal((int)(this.value * 100.0) + "%");
            this.setMessage(Text.translatable(AUDIO_VOLUME_TEXT_KEY).append(": ").append(text));
        }

        @Override
        protected void applyValue() {
            this.changedListener.accept((float) this.value);
        }

    }

    /**
     * Custom slider widget for rotation in degrees (-180 to +180).
     */
    private static class RotationSliderWidget extends SliderWidget {

        private Consumer<Float> changedListener;

        public RotationSliderWidget(int x, int y, int width, int height, float degrees) {
            super(x, y, width, height, Text.empty(), (degrees + 180f) / 360f);
            this.updateMessage();
        }

        public void setChangedListener(Consumer<Float> changedListener) {
            this.changedListener = changedListener;
        }

        public float getRotation() {
            return (float) (this.value * 360.0 - 180.0);
        }

        @Override
        protected void updateMessage() {
            int deg = (int) Math.round(this.getRotation());
            this.setMessage(Text.literal(deg + "\u00b0"));
        }

        @Override
        protected void applyValue() {
            this.changedListener.accept(this.getRotation());
        }

    }

    /**
     * Custom slider widget for screen curvature (0 to 1).
     */
    private static class CurvatureSliderWidget extends SliderWidget {

        private Consumer<Float> changedListener;

        public CurvatureSliderWidget(int x, int y, int width, int height, float value) {
            super(x, y, width, height, Text.empty(), Math.max(0f, Math.min(1f, value)));
            this.updateMessage();
        }

        public void setChangedListener(Consumer<Float> changedListener) {
            this.changedListener = changedListener;
        }

        public float getCurvature() {
            return (float) this.value;
        }

        @Override
        protected void updateMessage() {
            int percent = (int) Math.round(this.getCurvature() * 100.0);
            this.setMessage(CURVATURE_TEXT.copy().append(": ").append(Text.literal(percent + "%")));
        }

        @Override
        protected void applyValue() {
            this.changedListener.accept(this.getCurvature());
        }

    }

    /**
     * Custom slider widget for display brightness (0 to 1).
     */
    private static class BrightnessSliderWidget extends SliderWidget {

        private Consumer<Float> changedListener;

        public BrightnessSliderWidget(int x, int y, int width, int height, float value) {
            super(x, y, width, height, Text.empty(), Math.max(0f, Math.min(1f, value)));
            this.updateMessage();
        }

        public void setChangedListener(Consumer<Float> changedListener) {
            this.changedListener = changedListener;
        }

        public float getBrightness() {
            return (float) this.value;
        }

        @Override
        protected void updateMessage() {
            int percent = (int) Math.round(this.getBrightness() * 100.0);
            this.setMessage(Text.translatable(BRIGHTNESS_TEXT_KEY).append(": ").append(Text.literal(percent + "%")));
        }

        @Override
        protected void applyValue() {
            this.changedListener.accept(this.getBrightness());
        }

    }

}