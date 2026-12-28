.PHONY: native test-native test-scala test build flatpak release clean

native:
	cd native && zig build

test-native:
	cd native && zig build && zig build test

test-scala: native
	scala-cli test --native scala test/scala/terma

test: test-native test-scala

build: native
	mkdir -p build
	scala-cli --power package --native scala -o build/terma --force

flatpak:
	bash packaging/flatpak/build-flatpak.sh

release:
	bash packaging/release/build-release.sh $(VERSION)

clean:
	rm -rf native/zig-out native/.zig-cache build dist .scala-build scala/.scala-build
