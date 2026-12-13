package io.github.gamesbyian.chunks;

// Linux-only driver for the existing JNI symbol. The fixture test supplies all descriptors.
final class LocalRarWorkerService {
    private native String decodeStage(boolean legacy, int budget, int[] roster, int output, byte[] password);

    public static void main(String[] args) {
        System.load(args[0]);
        byte[] password;
        switch (args[1]) {
            case "absent": password = null; break;
            case "incorrect": password = new byte[] { 'x' }; break;
            case "fixture": password = new byte[] { '1' }; break; // published rar-stream test value
            default: throw new IllegalArgumentException();
        }
        int[] inputs = java.util.Arrays.stream(args, 3, args.length).mapToInt(Integer::parseInt).toArray();
        String manifest = new LocalRarWorkerService().decodeStage(false, 3168649, inputs,
                Integer.parseInt(args[2]), password);
        if (manifest != null) System.out.print(manifest);
    }
}
