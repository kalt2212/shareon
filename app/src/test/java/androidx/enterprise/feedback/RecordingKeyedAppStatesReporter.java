package androidx.enterprise.feedback;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public final class RecordingKeyedAppStatesReporter extends KeyedAppStatesReporter {
    public final List<KeyedAppState> states = new ArrayList<>();

    @Override public void setStates(Collection<KeyedAppState> states) {
        this.states.addAll(states);
    }

    @Override public void setStates(Collection<KeyedAppState> states, KeyedAppStatesCallback callback) {
        setStates(states);
    }

    @Override public void setStatesImmediate(Collection<KeyedAppState> states) {
        setStates(states);
    }

    @Override public void setStatesImmediate(Collection<KeyedAppState> states, KeyedAppStatesCallback callback) {
        setStates(states);
    }
}
