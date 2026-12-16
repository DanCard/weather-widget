CC = gcc
CFLAGS = -O3 -Wall
TARGET = genmon-weather-bin
PANEL_TARGET = weather-widget-panel
SRC = genmon-weather.c

.PHONY: all clean install

all: $(TARGET) $(PANEL_TARGET)

$(TARGET): $(SRC)
	$(CC) $(CFLAGS) $(SRC) -o $(TARGET)

$(PANEL_TARGET): $(TARGET)
	cp $(TARGET) $(PANEL_TARGET)

clean:
	rm -f $(TARGET) $(PANEL_TARGET)

install: all
	@echo "Binaries built at $(PWD)/$(TARGET) and $(PWD)/$(PANEL_TARGET)"
	@echo "XFCE Genmon command: $(PWD)/$(PANEL_TARGET)"
	@echo "Waybar command:      $(PWD)/$(PANEL_TARGET) --format waybar"
