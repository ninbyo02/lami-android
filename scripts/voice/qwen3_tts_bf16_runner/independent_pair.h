namespace independent_pair {

constexpr int kLanes = 2;
using RowInputs = std::array<const float*, kLanes>;

struct StepOutput {
    const float* hidden;
    const float* keys;
    const float* values;

    const float* hidden_row(size_t lane) const { return hidden + lane * kWidth; }

    static size_t head_offset(size_t layer, size_t lane, size_t head) {
        return ((layer * kLanes + lane) * kHeads + head) * kHeadWidth;
    }
};

// One position at a time, independent KV buffers and input rows within the model ABI.
class Predictor {
public:
    explicit Predictor(const char* model)
        : module_(model, Module::LoadMode::Mmap), keys_(kLanes * kSlots * kRow), values_(kLanes * kSlots * kRow),
          input_(make_tensor_ptr({kLanes, 1, kWidth}, activations_.data())),
          key_(make_tensor_ptr({kLayers, kLanes, kHeads, kSlots, kHeadWidth}, keys_.data())),
          value_(make_tensor_ptr({kLayers, kLanes, kHeads, kSlots, kHeadWidth}, values_.data())),
          cos_(make_tensor_ptr({kLanes, 1, kHeadWidth}, cosines_.data())),
          sin_(make_tensor_ptr({kLanes, 1, kHeadWidth}, sines_.data())),
          mask_(make_tensor_ptr({kLanes, 1, 1, kSlots}, masks_.data())),
          slot_(make_tensor_ptr({kLanes}, slots_.data(), ScalarType::Long)),
          inputs_{*input_, *key_, *value_, *cos_, *sin_, *mask_, *slot_} {
        if (module_.load_forward() != Error::Ok) throw std::runtime_error("Cannot load independent two-row Code Predictor");
        reset();
    }

    void reset() {
        std::fill(keys_.begin(), keys_.end(), 0.0f);
        std::fill(values_.begin(), values_.end(), 0.0f);
        masks_.fill(-1.0e9f);
    }

    void prepare(const RowInputs& activations, const RowInputs& cosines, const RowInputs& sines, int position) {
        slots_.fill(position);
        for (size_t lane = 0; lane < kLanes; ++lane) {
            std::copy_n(activations[lane], kWidth, activations_.data() + lane * kWidth);
            std::copy_n(cosines[lane], kHeadWidth, cosines_.data() + lane * kHeadWidth);
            std::copy_n(sines[lane], kHeadWidth, sines_.data() + lane * kHeadWidth);
            masks_[lane * kSlots + position] = 0.0f;
        }
    }

    StepOutput forward() {
        const auto output = module_.forward(inputs_);
        if (!output.ok() || output->size() != 3 || (*output)[0].toTensor().numel() != kLanes * kWidth ||
            (*output)[1].toTensor().numel() != kLanes * kRow || (*output)[2].toTensor().numel() != kLanes * kRow) {
            throw std::runtime_error("Independent Code Predictor forward failed");
        }
        return {(*output)[0].toTensor().const_data_ptr<float>(), (*output)[1].toTensor().const_data_ptr<float>(),
                (*output)[2].toTensor().const_data_ptr<float>()};
    }

    void commit(const StepOutput& step, int position) {
        for (size_t head = 0; head < kLanes * kLayers * kHeads; ++head) {
            const auto start = head * kHeadWidth;
            const auto slot = (head * kSlots + position) * kHeadWidth;
            std::copy_n(step.keys + start, kHeadWidth, keys_.data() + slot);
            std::copy_n(step.values + start, kHeadWidth, values_.data() + slot);
        }
    }

private:
    Module module_;
    std::vector<float> keys_, values_;
    std::array<float, kLanes * kWidth> activations_{};
    std::array<float, kLanes * kHeadWidth> cosines_{}, sines_{};
    std::array<float, kLanes * kSlots> masks_{};
    std::array<int64_t, kLanes> slots_{};
    et::extension::TensorPtr input_, key_, value_, cos_, sin_, mask_, slot_;
    std::vector<EValue> inputs_;
};

}  // namespace independent_pair
